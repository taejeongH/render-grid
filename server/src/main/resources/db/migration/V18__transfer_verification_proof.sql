-- Storage가 반환한 type과 서버 단일 PUT 허가에 의한 검증 근거를 구분한다.
ALTER TABLE result_transfer ADD COLUMN verification_proof VARCHAR;
-- 명시 hold 후 HELD가 된 기존 근거도 보존한다. state만으로 이관 대상을 고르지 않는다.
UPDATE result_transfer SET verification_proof = 'STORAGE_CHECKSUM' WHERE version_id IS NOT NULL;
ALTER TABLE result_transfer DROP CONSTRAINT ck_transfer_verification;
ALTER TABLE result_transfer ADD CONSTRAINT ck_transfer_verification CHECK (
    (version_id IS NULL AND storage_checksum_algorithm IS NULL AND storage_checksum_type IS NULL
        AND storage_checksum_value IS NULL AND verification_proof IS NULL)
    OR (version_id IS NOT NULL AND storage_checksum_algorithm IS NOT NULL AND storage_checksum_algorithm = 'SHA256'
        AND storage_checksum_value IS NOT NULL AND btrim(storage_checksum_value) <> ''
        AND verification_proof IS NOT NULL
        AND ((verification_proof = 'STORAGE_CHECKSUM' AND storage_checksum_type IS NOT NULL
                AND storage_checksum_type IN ('FULL_OBJECT', 'COMPOSITE'))
            OR (verification_proof = 'AUTHORIZED_SINGLE_PUT' AND storage_checksum_type IS NULL
                AND upload_mode = 'PUT' AND multipart_upload_id IS NULL
                AND storage_target_fingerprint IS NOT NULL AND upload_authorized_until IS NOT NULL)))
);
