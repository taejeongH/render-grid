package io.rendergrid.server.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

@ConfigurationProperties("rendergrid.upload")
public record ProjectUploadProperties(@DefaultValue("5GB") DataSize maxArchiveSize,
                                      @DefaultValue("25GB") DataSize maxExpandedSize,
                                      @DefaultValue("10000") int maxEntries) {
    public ProjectUploadProperties {
        if (maxArchiveSize == null || maxArchiveSize.toBytes() <= 0
                || maxArchiveSize.toBytes() > Long.MAX_VALUE - 1024 * 1024
                || maxExpandedSize == null || maxExpandedSize.toBytes() <= 0 || maxEntries <= 0) {
            throw new IllegalArgumentException("업로드 크기와 압축 해제 크기 및 항목 수 제한은 양수여야 하며 요청 크기를 계산할 수 있어야 합니다.");
        }
    }
}
