-- 실행 권한 만료와 Worker가 확인한 중단을 구분하며 기존 이력과 현재 참조는 보존한다.
ALTER TABLE task_attempt DROP CONSTRAINT task_attempt_status_check;
ALTER TABLE task_attempt ADD CONSTRAINT task_attempt_status_check
    CHECK (status IN ('ASSIGNED', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'));
