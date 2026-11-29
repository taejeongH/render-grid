package io.rendergrid.server.domain.output.dto;

import java.time.Instant;
import java.util.Locale;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;

public record ConfirmedOutput(long id, int frameNumber, String fileFormat, long fileSize,
                              Instant createdAt, String storagePath, String outputPrefix, ResultStorageBackend storageBackend,
                              String bucket, String objectKey, String versionId, String storageTargetFingerprint) {
    public ConfirmedOutput(long id, int frameNumber, String fileFormat, long fileSize, Instant createdAt,
                           String storagePath, String outputPrefix, ResultStorageBackend storageBackend) {
        this(id,frameNumber,fileFormat,fileSize,createdAt,storagePath,outputPrefix,storageBackend,null,null,null,null);
    }
    public ConfirmedOutput(long id, int frameNumber, String fileFormat, long fileSize, Instant createdAt,
                           String storagePath, String outputPrefix) {
        this(id, frameNumber, fileFormat, fileSize, createdAt, storagePath, outputPrefix, ResultStorageBackend.DISK);
    }
    public ConfirmedOutput(long id, int frameNumber, String fileFormat, long fileSize, Instant createdAt, String storagePath) {
        this(id, frameNumber, fileFormat, fileSize, createdAt, storagePath, null);
    }
    public void requireDiskReader() {
        if (storageBackend != ResultStorageBackend.DISK)
            throw new BusinessException(OutputErrorCode.OUTPUT_STORAGE_UNAVAILABLE);
    }
    /** 기존 이름을 보존하고 접두사가 있으면 부호와 숫자를 분리해 최소 4자리로 표시한다. */
    public String fileName() {
        String stem = outputPrefix == null || outputPrefix.isEmpty() ? "frame-" + frameNumber
                : outputPrefix + "." + (frameNumber < 0 ? "-" : "")
                    + String.format(Locale.ROOT, "%04d", Math.abs((long) frameNumber));
        return stem + "." + fileFormat.toLowerCase(Locale.ROOT);
    }
}
