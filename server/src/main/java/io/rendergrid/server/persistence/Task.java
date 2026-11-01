package io.rendergrid.server.persistence;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "task")
public class Task {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_id", nullable = false)
    private Long jobId;

    @Column(name = "frame_number", nullable = false)
    private int frameNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private TaskStatus status;

    @Column(name = "execution_round", nullable = false)
    private int executionRound;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    @Column(name = "current_attempt_id", nullable = true)
    private Long currentAttemptId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Task() {}

    public Task(
            Long jobId,
            int frameNumber,
            TaskStatus status,
            int executionRound,
            int retryCount,
            Long currentAttemptId,
            Instant createdAt,
            Instant updatedAt) {
        this.jobId = jobId;
        this.frameNumber = frameNumber;
        this.status = status;
        this.executionRound = executionRound;
        this.retryCount = retryCount;
        this.currentAttemptId = currentAttemptId;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    public Long getId() { return id; }
    public Long getJobId() { return jobId; }
    public int getFrameNumber() { return frameNumber; }
    public TaskStatus getStatus() { return status; }
    public int getExecutionRound() { return executionRound; }
    public int getRetryCount() { return retryCount; }
    public Long getCurrentAttemptId() { return currentAttemptId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    // 순환 참조는 Task와 Attempt를 저장한 후 연결하며, DB 복합 외래 키로도 소속을 검증한다.
    public void referenceAttempt(TaskAttempt attempt) {
        if (id == null || attempt.getId() == null || !id.equals(attempt.getTaskId())) {
            throw new IllegalArgumentException("Attempt must be persisted and belong to this Task");
        }
        currentAttemptId = attempt.getId();
    }
}
