package io.rendergrid.server.domain.worker.service;

import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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

    public WorkerDetectionScheduler(WorkerDetectionService workerDetectionService, Clock clock) {
        this.workerDetectionService = workerDetectionService;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${rendergrid.worker.detection-delay:5s}")
    public void scan() {
        try {
            workerDetectionService.scan();
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("event", "detection_scan").addKeyValue("result", "error")
                    .addKeyValue("observed_at", clock.instant())
                    .setCause(failure).log("장애 후보 조회 실패, 다음 검사에서 재시도");
        }
    }
}
