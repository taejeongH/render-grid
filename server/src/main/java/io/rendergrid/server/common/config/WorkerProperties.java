package io.rendergrid.server.common.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("rendergrid.worker")
public record WorkerProperties(String apiToken, @DefaultValue("60s") Duration leaseDuration) {
    public WorkerProperties {
        if (apiToken == null || apiToken.isBlank() || apiToken.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("내부 API 인증 토큰은 공백 없이 설정해야 합니다.");
        }
        if (leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()
                || leaseDuration.compareTo(Duration.ofDays(365)) > 0 || leaseDuration.toMillis() < 1) {
            throw new IllegalArgumentException("Lease 유효기간은 1밀리초 이상 365일 이하여야 합니다.");
        }
    }

    @Override public String toString() { return "WorkerProperties[apiToken=보호됨, leaseDuration=" + leaseDuration + "]"; }
}
