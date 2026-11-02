-- 실행 관측 정보는 결과 확정과 재시도 상태 전이로부터 분리한다.
ALTER TABLE task_attempt ADD COLUMN execution_duration_millis BIGINT CHECK (execution_duration_millis >= 0);
ALTER TABLE task_attempt ADD COLUMN process_exit_code INTEGER;
ALTER TABLE task_attempt ADD COLUMN execution_reported_at TIMESTAMP WITH TIME ZONE;
