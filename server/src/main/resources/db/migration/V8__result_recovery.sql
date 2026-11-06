-- 기존 실행은 복구 자격을 소급 발급하지 않으며 기존 결과 출처를 유지한다.
ALTER TABLE task_attempt ADD COLUMN recovery_secret_hash VARCHAR(64);
ALTER TABLE task_attempt ADD COLUMN input_fingerprint VARCHAR(64);
ALTER TABLE task_attempt ADD COLUMN stop_requested_at TIMESTAMPTZ;
ALTER TABLE task_attempt ADD COLUMN stop_confirmed_at TIMESTAMPTZ;
ALTER TABLE task_attempt ADD COLUMN stop_reason VARCHAR(40);
ALTER TABLE task_attempt ADD COLUMN execution_stopped_at TIMESTAMPTZ;
ALTER TABLE task_attempt ADD CONSTRAINT ck_attempt_stop_confirmation
    CHECK (stop_confirmed_at IS NULL OR stop_requested_at IS NOT NULL);
ALTER TABLE render_output ADD COLUMN adopted_at TIMESTAMPTZ;
ALTER TABLE render_output ADD COLUMN sha256 VARCHAR(64);
