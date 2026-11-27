-- 기존 조회와 정리는 디스크 경로만 지원한다. S3 확정 결과는 후속 호환 작업 전까지 허용하지 않는다.
ALTER TABLE render_output ADD COLUMN storage_backend VARCHAR NOT NULL DEFAULT 'DISK';
ALTER TABLE render_output ADD CONSTRAINT ck_output_backend_foundation CHECK (storage_backend = 'DISK');

-- 현재 HTTP 흐름은 이 이력을 만들지 않는다. 소유권을 버리는 자동 연쇄 삭제도 하지 않는다.
CREATE TABLE result_transfer (
    id UUID PRIMARY KEY,
    row_version BIGINT NOT NULL DEFAULT 0,
    task_id BIGINT NOT NULL,
    attempt_id BIGINT NOT NULL,
    execution_round INTEGER NOT NULL CHECK (execution_round >= 1),
    input_fingerprint VARCHAR(64) NOT NULL CHECK (input_fingerprint ~ '^[0-9a-fA-F]{64}$'),
    purpose VARCHAR NOT NULL CHECK (purpose IN ('NORMAL', 'CANDIDATE')),
    bucket VARCHAR NOT NULL CHECK (btrim(bucket) <> ''),
    object_key VARCHAR NOT NULL CHECK (btrim(object_key) <> ''),
    expected_size BIGINT NOT NULL CHECK (expected_size > 0),
    file_format VARCHAR NOT NULL CHECK (file_format IN ('PNG', 'EXR')),
    worker_whole_sha256 VARCHAR(64) NOT NULL CHECK (worker_whole_sha256 ~ '^[0-9a-fA-F]{64}$'),
    multipart_upload_id VARCHAR CHECK (btrim(multipart_upload_id) <> ''),
    version_id VARCHAR CHECK (btrim(version_id) <> '' AND version_id <> 'null'),
    storage_checksum_algorithm VARCHAR,
    storage_checksum_type VARCHAR,
    storage_checksum_value VARCHAR,
    state VARCHAR NOT NULL CHECK (state IN ('ISSUED', 'VERIFIED', 'HELD')),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_transfer_attempt FOREIGN KEY (task_id, attempt_id)
        REFERENCES task_attempt(task_id, id) ON DELETE RESTRICT,
    CONSTRAINT uq_transfer_object UNIQUE (bucket, object_key),
    CONSTRAINT ck_transfer_verification CHECK (
        (version_id IS NULL AND storage_checksum_algorithm IS NULL
            AND storage_checksum_type IS NULL AND storage_checksum_value IS NULL)
        OR (version_id IS NOT NULL AND storage_checksum_algorithm IS NOT NULL
            AND storage_checksum_algorithm = 'SHA256' AND storage_checksum_type IS NOT NULL
            AND storage_checksum_type IN ('FULL_OBJECT', 'COMPOSITE')
            AND storage_checksum_value IS NOT NULL AND btrim(storage_checksum_value) <> '')
    ),
    CONSTRAINT ck_transfer_verified_state CHECK (state <> 'VERIFIED' OR version_id IS NOT NULL)
);
CREATE INDEX ix_transfer_attempt ON result_transfer(attempt_id);
