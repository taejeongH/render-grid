package io.rendergrid.server.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** 대기 요청은 DB에 보관하고 실행 슬롯 수만 제한한다. */
@ConfigurationProperties("rendergrid.metadata.queue")
public record MetadataQueueProperties(@DefaultValue("1") int concurrency) {
    public MetadataQueueProperties {
        if (concurrency < 1) throw new IllegalArgumentException("동시 분석 수는 양수여야 합니다.");
    }
}
