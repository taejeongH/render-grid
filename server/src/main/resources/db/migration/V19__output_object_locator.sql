-- DISK 기존 경로는 그대로 유지하고 S3의 정확한 버전과 검증 근거를 별도 필드에 보존한다.
ALTER TABLE render_output DROP CONSTRAINT ck_output_backend_foundation;
ALTER TABLE render_output ALTER COLUMN storage_path DROP NOT NULL;
ALTER TABLE render_output ADD COLUMN storage_bucket VARCHAR;
ALTER TABLE render_output ADD COLUMN storage_object_key VARCHAR;
ALTER TABLE render_output ADD COLUMN storage_version_id VARCHAR;
ALTER TABLE render_output ADD COLUMN result_transfer_id UUID UNIQUE;
ALTER TABLE render_output ADD COLUMN verification_proof VARCHAR;
ALTER TABLE render_output ADD COLUMN storage_checksum_type VARCHAR;
ALTER TABLE render_output ADD COLUMN storage_checksum_value VARCHAR;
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
            OR (verification_proof = 'STORAGE_CHECKSUM' AND storage_checksum_type IS NOT NULL AND storage_checksum_type = 'FULL_OBJECT')))
);
ALTER TABLE result_transfer ADD CONSTRAINT uq_transfer_output_owner UNIQUE (id, task_id, attempt_id);
-- 기존 삭제 TX가 근거 인계 후 output을 제거할 수 있게 검사만 커밋까지 미룬다. CASCADE는 하지 않는다.
ALTER TABLE render_output ADD CONSTRAINT fk_output_transfer_owner
    FOREIGN KEY (result_transfer_id, task_id, attempt_id) REFERENCES result_transfer(id, task_id, attempt_id)
    DEFERRABLE INITIALLY DEFERRED;
