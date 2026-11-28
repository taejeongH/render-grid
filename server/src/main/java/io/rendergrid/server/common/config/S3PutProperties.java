package io.rendergrid.server.common.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("rendergrid.s3-put")
public record S3PutProperties(boolean testEnabled, URI endpoint, String region, String bucket,
                              String accessKey, String secretKey, Duration urlTtl, long maxFileSize) {
    public S3PutProperties {
        if (testEnabled && (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null || endpoint.getFragment() != null
                || !("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                || blank(region) || blank(bucket) || blank(accessKey) || blank(secretKey)
                || urlTtl == null || urlTtl.compareTo(Duration.ofSeconds(1)) < 0
                || urlTtl.compareTo(Duration.ofDays(7)) > 0 || maxFileSize < 1)) {
            throw new IllegalArgumentException("TEST S3에는 명시한 endpoint·서버 자격·버킷·1초~7일 URL 수명·양수 크기 상한이 필요합니다.");
        }
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    public void requireStorageAccess() {
        if (endpoint == null || endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null
                || endpoint.getFragment() != null || !("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                || blank(region) || blank(bucket) || blank(accessKey) || blank(secretKey))
            throw new IllegalArgumentException("TEST S3 읽기에는 명시한 endpoint·region·bucket·서버 자격이 필요합니다.");
    }
    @Override public String toString() { return "S3PutProperties[testEnabled=" + testEnabled + ", 비밀 설정 생략]"; }
}
