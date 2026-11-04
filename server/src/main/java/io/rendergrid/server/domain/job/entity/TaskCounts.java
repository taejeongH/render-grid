package io.rendergrid.server.domain.job.entity;

public record TaskCounts(long pending, long running, long completed, long failed, long cancelled) {
    public TaskCounts {
        if (pending < 0 || running < 0 || completed < 0 || failed < 0 || cancelled < 0) {
            throw new IllegalArgumentException("Task 개수는 음수일 수 없습니다.");
        }
    }

    public long total() { return pending + running + completed + failed + cancelled; }
    /**
     * 실패·취소를 완료로 세지 않고 성공한 Task 비율만 진행률로 반환한다.
     */
    public double progressPercent() { return total() == 0 ? 0 : completed * 100.0 / total(); }

    /**
     * 취소 요청 여부를 우선해 Job 상태를 계산하고 그 외에는 성공·실패 조합으로 최종 상태를 정한다.
     * 자동 재시도 대기 Task가 남으면 Job을 종료하지 않으며 취소 없는 CANCELLED Task는 불변식 위반으로 거부한다.
     */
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
