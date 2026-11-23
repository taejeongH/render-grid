package io.rendergrid.server.domain.metadata.service;

import io.rendergrid.server.common.config.MetadataQueueProperties;
import io.rendergrid.server.domain.metadata.repository.MetadataAnalysisRepository;
import io.rendergrid.server.domain.project.service.ProjectAnalysisUseService;
import java.time.Clock;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 실행 슬롯만 메모리에 유지한다. 접수된 대기열은 서버 재시작에도 DB에 남는다. */
@Component
@ConditionalOnProperty(name = "rendergrid.metadata.queue.enabled", havingValue = "true", matchIfMissing = true)
public class MetadataAnalysisWorker implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(MetadataAnalysisWorker.class);
    private final MetadataAnalysisRepository metadataAnalysisRepository;
    private final MetadataAnalysisService metadataAnalysisService;
    private final ProjectAnalysisUseService projectAnalysisUseService;
    private final Clock clock;
    private final int concurrency;
    private final ExecutorService executor;
    private final Set<Long> submitted = ConcurrentHashMap.newKeySet();
    private long recoveryCursor;
    private boolean closed;

    public MetadataAnalysisWorker(MetadataAnalysisRepository metadataAnalysisRepository, MetadataAnalysisService metadataAnalysisService,
            ProjectAnalysisUseService projectAnalysisUseService, MetadataQueueProperties metadataQueueProperties, Clock clock) {
        this.metadataAnalysisRepository = metadataAnalysisRepository;
        this.metadataAnalysisService = metadataAnalysisService;
        this.projectAnalysisUseService = projectAnalysisUseService;
        this.clock = clock;
        concurrency = metadataQueueProperties.concurrency();
        executor = Executors.newFixedThreadPool(concurrency, Thread.ofPlatform().name("metadata-analysis-", 0).factory());
    }

    /** 실행 중 기록은 순환 검사하고, 빈 슬롯만큼만 DB 대기열에서 제출한다. */
    @Scheduled(fixedDelayString = "${rendergrid.metadata.queue.scan-delay:1s}")
    public synchronized void scan() {
        if (closed) return;
        try {
            try { projectAnalysisUseService.recoverUnlinked(); }
            catch (Exception failure) { log.error("연결 전 원본 사용 기록 조회·복구 실패", failure); }
            var recovering = metadataAnalysisRepository.running(recoveryCursor, 64);
            for (long id : recovering) {
                if (submitted.contains(id)) continue;
                try { metadataAnalysisService.recover(id); }
                catch (Exception failure) { log.error("이전 분석 복구 실패. analysisId={}", id, failure); }
            }
            recoveryCursor = recovering.size() < 64 ? 0 : recovering.getLast();
            long occupied = metadataAnalysisRepository.occupiedSlots(Set.copyOf(submitted));
            int available = (int) Math.max(0, concurrency - occupied);
            if (available == 0) return;
            for (long id : metadataAnalysisRepository.pending(clock.instant(), available)) {
                if (submitted.size() >= concurrency) break;
                if (!submitted.add(id)) continue;
                try {
                    executor.execute(() -> {
                        try { metadataAnalysisService.execute(id); }
                        finally { submitted.remove(id); }
                    });
                } catch (RuntimeException failure) { submitted.remove(id); throw failure; }
            }
        } catch (Exception failure) { log.error("분석 대기열 검사 실패", failure); }
    }

    @Override public synchronized void destroy() {
        closed = true;
        executor.shutdownNow();
        try { executor.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
    }
}
