-- 기존 DISK/PUT 행과 FK는 유지한다. Multipart whole SHA는 저장소 FULL_OBJECT 검증값이 아니라 관리 Worker 신뢰값이다.
ALTER TABLE render_output DROP CONSTRAINT ck_output_locator;
ALTER TABLE render_output ADD CONSTRAINT ck_output_locator CHECK (
    (storage_backend = 'DISK' AND storage_path IS NOT NULL
        AND storage_bucket IS NULL AND storage_object_key IS NULL AND storage_version_id IS NULL
        AND result_transfer_id IS NULL AND verification_proof IS NULL
        AND storage_checksum_type IS NULL AND storage_checksum_value IS NULL)
    OR (storage_backend = 'S3' AND storage_path IS NULL
        AND storage_bucket IS NOT NULL AND btrim(storage_bucket) <> ''
        AND storage_object_key IS NOT NULL AND btrim(storage_object_key) <> ''
        AND storage_version_id IS NOT NULL AND btrim(storage_version_id) <> '' AND storage_version_id <> 'null'
        AND result_transfer_id IS NOT NULL AND verification_proof IS NOT NULL
        AND sha256 IS NOT NULL AND sha256 ~ '^[0-9a-fA-F]{64}$'
        AND storage_checksum_value IS NOT NULL AND btrim(storage_checksum_value) <> ''
        AND ((verification_proof = 'AUTHORIZED_SINGLE_PUT' AND storage_checksum_type IS NULL)
            OR (verification_proof = 'STORAGE_CHECKSUM' AND storage_checksum_type IS NOT NULL AND storage_checksum_type = 'FULL_OBJECT')
            OR (verification_proof = 'TRUSTED_WORKER_MULTIPART' AND storage_checksum_type IS NOT NULL AND storage_checksum_type = 'COMPOSITE')))
);
