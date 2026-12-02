-- 기존 PUT 행은 null을 유지한다. 새 계획·진행권·관측 근거는 삭제 인계의 to_jsonb에 함께 남는다.
ALTER TABLE result_transfer ADD COLUMN multipart_plan TEXT;
ALTER TABLE result_transfer ADD COLUMN multipart_operation VARCHAR;
ALTER TABLE result_transfer ADD COLUMN multipart_completion_manifest TEXT;
ALTER TABLE result_transfer ADD COLUMN multipart_receipt TEXT;
ALTER TABLE result_transfer DROP CONSTRAINT ck_transfer_put_authorization;
ALTER TABLE result_transfer ADD CONSTRAINT ck_transfer_put_authorization CHECK (
    (storage_target_fingerprint IS NULL AND upload_authorized_until IS NULL)
    OR (storage_target_fingerprint IS NOT NULL AND storage_target_fingerprint ~ '^[0-9a-f]{64}$'
        AND upload_authorized_until IS NOT NULL AND upload_mode IN ('PUT','MULTIPART'))
);
ALTER TABLE result_transfer ADD CONSTRAINT ck_transfer_multipart_plan CHECK (
    (multipart_plan IS NULL AND multipart_operation IS NULL
        AND multipart_completion_manifest IS NULL AND multipart_receipt IS NULL)
    OR (multipart_plan IS NOT NULL AND btrim(multipart_plan) <> '' AND jsonb_typeof(multipart_plan::jsonb) = 'object' AND upload_mode = 'MULTIPART'
        AND storage_target_fingerprint IS NOT NULL AND upload_authorized_until IS NOT NULL
        AND multipart_operation IS NOT NULL AND multipart_operation IN ('CREATING','READY','COMPLETING','COMPLETED','ABORTING','ABORTED')
        AND (multipart_operation = 'CREATING' OR multipart_upload_id IS NOT NULL)
        AND (multipart_operation NOT IN ('COMPLETING','COMPLETED') OR multipart_completion_manifest IS NOT NULL)
        AND (multipart_operation <> 'COMPLETED' OR (version_id IS NOT NULL AND storage_checksum_type = 'COMPOSITE')))
);
