package io.rendergrid.server.domain.output.model;

/** 위치를 표현할 뿐 읽기 권한이나 결과 확정을 부여하지 않는다. */
public record ResultLocator(ResultStorageBackend backend, String storagePath,
                            String bucket, String objectKey, String versionId) {
    public ResultLocator {
        if (backend == null) throw new IllegalArgumentException("저장소 종류가 필요합니다.");
        if (backend == ResultStorageBackend.DISK) {
            requireText(storagePath);
            if (bucket != null || objectKey != null || versionId != null)
                throw new IllegalArgumentException("디스크 위치에 객체 저장소 식별자를 섞을 수 없습니다.");
        } else {
            if (storagePath != null) throw new IllegalArgumentException("객체 위치에 디스크 경로를 섞을 수 없습니다.");
            requireText(bucket); requireText(objectKey); requireText(versionId);
            if ("null".equals(versionId)) throw new IllegalArgumentException("고정된 객체 버전이 필요합니다.");
        }
    }

    public static ResultLocator disk(String storagePath) {
        return new ResultLocator(ResultStorageBackend.DISK, storagePath, null, null, null);
    }

    public static ResultLocator s3(String bucket, String objectKey, String versionId) {
        return new ResultLocator(ResultStorageBackend.S3, null, bucket, objectKey, versionId);
    }

    private static void requireText(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("저장 위치 식별자가 필요합니다.");
    }
}
