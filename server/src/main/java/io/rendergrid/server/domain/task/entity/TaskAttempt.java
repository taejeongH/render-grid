package io.rendergrid.server.domain.task.entity;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "task_attempt")
public class TaskAttempt {
    public void fail(String reason, String message, Instant now) {
        if (!isActive()) throw new IllegalStateException("활성 Attempt만 실패 처리할 수 있습니다.");
        failureReason = reason;
        errorMessage = message;
        status = AttemptStatus.FAILED;
        finishedAt = now;
    }
    @Column(name = "execution_duration_millis")
    private Long executionDurationMillis;

    @Column(name = "process_exit_code")
    private Integer processExitCode;

    @Column(name = "execution_reported_at")
    private Instant executionReportedAt;

    public void recordExecution(long durationMillis, Integer exitCode, String reason, String message, Instant now) {
        executionDurationMillis = durationMillis;
        processExitCode = exitCode;
        failureReason = reason;
        errorMessage = message;
        executionReportedAt = now;
    }

    public void cancel(Instant now) {
        if (!isActive()) throw new IllegalStateException("활성 Attempt만 취소할 수 있습니다.");
        status = AttemptStatus.CANCELLED;
        finishedAt = now;
    }

    public void complete(Instant now) {
        if (status != AttemptStatus.RUNNING) {
            throw new IllegalStateException("실행 중인 Attempt만 완료할 수 있습니다.");
        }
        status = AttemptStatus.COMPLETED;
        finishedAt = now;
    }

    public boolean isActive() { return status == AttemptStatus.ASSIGNED || status == AttemptStatus.RUNNING; }

    public void renewLease(Instant expiresAt) { leaseExpiresAt = expiresAt; }

    public void start(Instant now) {
        if (status == AttemptStatus.RUNNING) return;
        if (status != AttemptStatus.ASSIGNED) {
            throw new IllegalStateException("할당된 Attempt만 시작할 수 있습니다.");
        }
        status = AttemptStatus.RUNNING;
        startedAt = now;
    }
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

}
