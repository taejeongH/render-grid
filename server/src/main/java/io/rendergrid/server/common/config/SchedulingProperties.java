package io.rendergrid.server.common.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("rendergrid.scheduler")
public record SchedulingProperties(@DefaultValue("PULL") Mode assignmentMode,
                                   @DefaultValue("1s") Duration scanInterval,
                                   @DefaultValue("64") int assignmentBatchSize,
                                   @DefaultValue("FASTEST") WorkerSelection workerSelection) {
    public enum Mode { PULL, CENTRAL_LONG_POLL }
    public enum WorkerSelection { FASTEST, RECEIVE_ORDER }

    public SchedulingProperties(Mode assignmentMode, Duration scanInterval, int assignmentBatchSize) {
        this(assignmentMode, scanInterval, assignmentBatchSize, WorkerSelection.FASTEST);
    }

    @ConstructorBinding
    public SchedulingProperties {
        if (assignmentMode == null || workerSelection == null || scanInterval == null || scanInterval.compareTo(Duration.ofMillis(1)) < 0
                || scanInterval.compareTo(Duration.ofMinutes(5)) > 0 || assignmentBatchSize < 1 || assignmentBatchSize > 1024) {
            throw new IllegalArgumentException("배정 모드, 1밀리초~5분 검사 간격과 1~1024건 배정 상한이 필요합니다.");
        }
    }
}
