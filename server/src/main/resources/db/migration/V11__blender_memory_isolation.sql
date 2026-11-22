-- 물리 메모리와 Blender의 격리 예산을 구분한다. 기존 Worker와 Task에는 제약이 없다.
ALTER TABLE worker ADD COLUMN render_memory_limit_bytes BIGINT
    CHECK (render_memory_limit_bytes > 0 AND render_memory_limit_bytes < 9223372036854775807);
ALTER TABLE task ADD COLUMN minimum_render_budget_bytes BIGINT CHECK (minimum_render_budget_bytes > 0);
ALTER TABLE task_attempt ADD COLUMN memory_limit_bytes BIGINT;
ALTER TABLE task_attempt ADD COLUMN memory_peak_bytes BIGINT;
ALTER TABLE task_attempt ADD COLUMN memory_oom_count BIGINT;
ALTER TABLE task_attempt ADD COLUMN memory_oom_kill_count BIGINT;
ALTER TABLE task_attempt ADD CONSTRAINT ck_attempt_memory_evidence CHECK (
    (memory_limit_bytes IS NULL AND memory_peak_bytes IS NULL AND memory_oom_count IS NULL AND memory_oom_kill_count IS NULL)
    OR (memory_limit_bytes IS NOT NULL AND memory_peak_bytes IS NOT NULL AND memory_oom_count IS NOT NULL
        AND memory_oom_kill_count IS NOT NULL AND memory_limit_bytes > 0
        AND memory_limit_bytes < 9223372036854775807 AND memory_peak_bytes >= 0
        AND memory_oom_count >= 0 AND memory_oom_kill_count >= 0));
