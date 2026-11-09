package io.rendergrid.server.common.config;

import java.time.Duration;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("rendergrid.worker")
public record WorkerProperties(String apiToken, @DefaultValue("60s") Duration leaseDuration,
                               @DefaultValue("60s") Duration offlineThreshold,
                               @DefaultValue("5s") Duration detectionDelay,
                               @DefaultValue("200") int detectionBatchSize) {
    public WorkerProperties(String apiToken, Duration leaseDuration) {
        this(apiToken, leaseDuration, Duration.ofSeconds(60), Duration.ofSeconds(5), 200);
    }

    @ConstructorBinding
    public WorkerProperties {
        validateDuration(offlineThreshold, "Worker 무응답 임계값");
        validateDuration(detectionDelay, "장애 검사 간격");
        if (detectionBatchSize < 1) {
            throw new IllegalArgumentException("장애 검사 배치 크기는 1 이상이어야 합니다.");
        }
        if (apiToken == null || apiToken.isBlank() || apiToken.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("내부 API 인증 토큰은 공백 없이 설정해야 합니다.");
        }
        if (leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()
                || leaseDuration.compareTo(Duration.ofDays(365)) > 0 || leaseDuration.toMillis() < 1) {
            throw new IllegalArgumentException("Lease 유효기간은 1밀리초 이상 365일 이하여야 합니다.");
        }
    }

    private static void validateDuration(Duration duration, String name) {
        if (duration == null || duration.compareTo(Duration.ofMillis(1)) < 0
                || duration.compareTo(Duration.ofDays(365)) > 0) {
            throw new IllegalArgumentException(name + "은 1밀리초 이상 365일 이하여야 합니다.");
        }
    }

    @Override public String toString() { return "WorkerProperties[apiToken=보호됨, leaseDuration=" + leaseDuration + "]"; }
}
