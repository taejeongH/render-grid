package io.rendergrid.server.common.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("rendergrid.s3-read.preview")
public record S3PreviewProperties(
        @DefaultValue("512MB") DataSize maxSourceSize,
        @DefaultValue("1") int maxConcurrentGenerations,
        @DefaultValue("2GB") DataSize maxWorkingSize,
        @DefaultValue("2GB") DataSize maxCacheSize,
        @DefaultValue("512MB") DataSize maxPngSize,
        @DefaultValue("120s") Duration downloadTimeout) {
    public S3PreviewProperties {
        if (maxSourceSize.toBytes() <= 0 || maxPngSize.toBytes() <= 0 || maxConcurrentGenerations < 1
                || downloadTimeout.isNegative() || downloadTimeout.isZero()
                || maxCacheSize.compareTo(maxPngSize) < 0 || maxWorkingSize.compareTo(maxSourceSize) < 0
                || maxWorkingSize.toBytes() - maxSourceSize.toBytes() < maxPngSize.toBytes()) {
            throw new IllegalArgumentException("S3 미리보기 크기, 동시 실행 수 또는 시간 제한이 올바르지 않습니다.");
        }
    }
}
