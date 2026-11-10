ALTER TABLE job ADD COLUMN last_assigned_at TIMESTAMP WITH TIME ZONE;

-- 이미 배정한 Job은 기존 Attempt 이력에서 마지막 배정 시각을 이어받는다.
UPDATE job
SET last_assigned_at = previous.assigned_at
FROM (
    SELECT task.job_id, max(attempt.assigned_at) AS assigned_at
    FROM task
    JOIN task_attempt attempt ON attempt.task_id = task.id
    GROUP BY task.job_id
) previous
WHERE job.id = previous.job_id;
