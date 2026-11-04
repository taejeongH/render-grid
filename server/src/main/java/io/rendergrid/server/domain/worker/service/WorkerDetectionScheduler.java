package io.rendergrid.server.domain.worker.service;

import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "rendergrid.worker.detection-enabled", havingValue = "true", matchIfMissing = true)
public class WorkerDetectionScheduler {
    private static final Logger log = LoggerFactory.getLogger(WorkerDetectionScheduler.class);
    private final WorkerDetectionService workerDetectionService;
    private final Clock clock;
    private volatile boolean ready;

    public WorkerDetectionScheduler(WorkerDetectionService workerDetectionService, Clock clock) {
        this.workerDetectionService = workerDetectionService;
        this.clock = clock;
    }

    /**
     * API 수용 후 DB에 남은 후보부터 다시 검사한다. 기동 검사가 실패해도 주기 검사가 재개한다.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        ready = true;
        scan();
    }

    /**
     * 설정된 주기로 장애 검사를 호출하며 후보 조회 실패를 기록해 다음 주기에도 검사가 계속되게 한다.
     */
    @Scheduled(fixedDelayString = "${rendergrid.worker.detection-delay:5s}")
    public void scan() {
        if (!ready) return;
        try {
            workerDetectionService.scan();
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("event", "detection_scan").addKeyValue("result", "error")
                    .addKeyValue("observed_at", clock.instant())
                    .setCause(failure).log("장애 후보 조회 실패, 다음 검사에서 재시도");
        }
    }
}
