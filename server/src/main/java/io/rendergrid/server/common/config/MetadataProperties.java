package io.rendergrid.server.common.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("rendergrid.metadata")
public record MetadataProperties(@DefaultValue("60s") Duration timeout,
                                 @DefaultValue("classpath:/metadata/analyze.py") String scriptLocation) {
    public MetadataProperties {
        if (timeout == null || timeout.isNegative() || timeout.isZero()
                || timeout.compareTo(Duration.ofMillis(Long.MAX_VALUE)) > 0 || timeout.toMillis() < 1) {
            throw new IllegalArgumentException("Metadata 분석 제한 시간은 밀리초 단위의 양수여야 합니다.");
        }
        if (scriptLocation == null || scriptLocation.isBlank()) {
            throw new IllegalArgumentException("Metadata 분석 스크립트 위치와 파일명을 설정해야 합니다.");
        }
    }
}
