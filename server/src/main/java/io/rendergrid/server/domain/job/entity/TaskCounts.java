package io.rendergrid.server.domain.job.entity;

public record TaskCounts(long pending, long running, long completed, long failed, long cancelled) {
    public TaskCounts {
        if (pending < 0 || running < 0 || completed < 0 || failed < 0 || cancelled < 0) {
            throw new IllegalArgumentException("Task 개수는 음수일 수 없습니다.");
        }
    }

    public long total() { return pending + running + completed + failed + cancelled; }
    public double progressPercent() { return total() == 0 ? 0 : completed * 100.0 / total(); }

    public JobStatus aggregate(JobStatus currentStatus) {
        if (total() == 0) throw new IllegalStateException("Job에는 Task가 하나 이상 있어야 합니다.");
        if (currentStatus == JobStatus.CANCELLING || currentStatus == JobStatus.CANCELLED) {
            return pending + running == 0 ? JobStatus.CANCELLED : JobStatus.CANCELLING;
        }
        if (cancelled > 0) throw new IllegalStateException("취소 요청이 없는 Job에는 취소된 Task가 존재할 수 없습니다.");
        if (pending + running > 0) {
            return currentStatus == JobStatus.PENDING && pending == total() ? JobStatus.PENDING : JobStatus.RUNNING;
        }
        if (completed == total()) return JobStatus.COMPLETED;
        return completed == 0 ? JobStatus.FAILED : JobStatus.PARTIALLY_COMPLETED;
    }
}
