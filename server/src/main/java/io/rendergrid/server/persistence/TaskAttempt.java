package io.rendergrid.server.persistence;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "task_attempt")
public class TaskAttempt {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "worker_id", nullable = false)
    private Long workerId;

    @Column(name = "execution_round", nullable = false)
    private int executionRound;

    @Column(name = "attempt_number", nullable = false)
    private int attemptNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private AttemptStatus status;

    @Column(name = "lease_expires_at", nullable = false)
    private Instant leaseExpiresAt;

    @Column(name = "assigned_at", nullable = false)
    private Instant assignedAt;

    @Column(name = "started_at", nullable = true)
    private Instant startedAt;

    @Column(name = "finished_at", nullable = true)
    private Instant finishedAt;

    @Column(name = "failure_reason", nullable = true)
    private String failureReason;

    @Column(name = "error_message", nullable = true, columnDefinition = "text")
    private String errorMessage;

    protected TaskAttempt() {}

    public TaskAttempt(
            Long taskId,
            Long workerId,
            int executionRound,
            int attemptNumber,
            AttemptStatus status,
            Instant leaseExpiresAt,
            Instant assignedAt,
            Instant startedAt,
            Instant finishedAt,
            String failureReason,
            String errorMessage) {
        this.taskId = taskId;
        this.workerId = workerId;
        this.executionRound = executionRound;
        this.attemptNumber = attemptNumber;
        this.status = status;
        this.leaseExpiresAt = leaseExpiresAt;
        this.assignedAt = assignedAt;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
        this.failureReason = failureReason;
        this.errorMessage = errorMessage;
    }

    public Long getId() { return id; }
    public Long getTaskId() { return taskId; }
    public Long getWorkerId() { return workerId; }
    public int getExecutionRound() { return executionRound; }
    public int getAttemptNumber() { return attemptNumber; }
    public AttemptStatus getStatus() { return status; }
    public Instant getLeaseExpiresAt() { return leaseExpiresAt; }
    public Instant getAssignedAt() { return assignedAt; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public String getFailureReason() { return failureReason; }
    public String getErrorMessage() { return errorMessage; }
}
