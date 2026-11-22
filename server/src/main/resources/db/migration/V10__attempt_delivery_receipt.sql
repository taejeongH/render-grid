-- 기존 실행의 자격과 시작 계약은 PULL로 보존한다.
ALTER TABLE task_attempt ADD COLUMN delivery_mode VARCHAR(24) NOT NULL DEFAULT 'PULL';
ALTER TABLE task_attempt ADD COLUMN received_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE task_attempt ADD CONSTRAINT attempt_delivery_mode_check
    CHECK (delivery_mode IN ('PULL', 'CENTRAL_LONG_POLL'));
ALTER TABLE task_attempt ADD CONSTRAINT attempt_receipt_binding_check
    CHECK (delivery_mode = 'PULL' OR
        (input_fingerprint IS NOT NULL AND
         ((received_at IS NULL AND recovery_secret_hash IS NULL) OR
          (received_at IS NOT NULL AND recovery_secret_hash IS NOT NULL))));
