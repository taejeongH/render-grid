-- 기존 전송의 Multipart 식별자 유무를 보존하며 신규 PUT 허가는 별도로 기록한다.
ALTER TABLE result_transfer ADD COLUMN upload_mode VARCHAR NOT NULL DEFAULT 'PUT';
UPDATE result_transfer SET upload_mode = 'MULTIPART' WHERE multipart_upload_id IS NOT NULL;
ALTER TABLE result_transfer ADD CONSTRAINT ck_transfer_upload_mode CHECK (upload_mode IN ('PUT', 'MULTIPART'));
ALTER TABLE result_transfer ADD COLUMN storage_target_fingerprint VARCHAR(64);
ALTER TABLE result_transfer ADD COLUMN upload_authorized_until TIMESTAMPTZ;
ALTER TABLE result_transfer ADD CONSTRAINT ck_transfer_put_authorization CHECK (
    (storage_target_fingerprint IS NULL AND upload_authorized_until IS NULL)
    OR (storage_target_fingerprint IS NOT NULL AND storage_target_fingerprint ~ '^[0-9a-f]{64}$'
        AND upload_authorized_until IS NOT NULL AND upload_mode = 'PUT')
);
