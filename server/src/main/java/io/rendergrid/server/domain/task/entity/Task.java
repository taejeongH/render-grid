package io.rendergrid.server.domain.task.entity;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "task")
public class Task {
    @Column(name = "retry_available_at")
    private Instant retryAvailableAt;

    public void fail(boolean retryable, Instant now, Instant availableAt) {
        if (status != TaskStatus.RUNNING) throw new IllegalStateException("실행 중인 Task만 실패 처리할 수 있습니다.");
        if (retryable && retryCount < 3) {
            retryCount++;
            status = TaskStatus.PENDING;
            retryAvailableAt = availableAt;
        } else {
            status = TaskStatus.FAILED;
            retryAvailableAt = null;
        }
        updatedAt = now;
    }

    public void retry(Instant now) {
        if (status != TaskStatus.FAILED) throw new IllegalStateException("최종 실패 Task만 재실행할 수 있습니다.");
        executionRound++;
        retryCount = 0;
        currentAttemptId = null;
        retryAvailableAt = null;
        status = TaskStatus.PENDING;
        updatedAt = now;
    }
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

    public void cancel(Instant now) {
        if (status != TaskStatus.PENDING && status != TaskStatus.RUNNING) {
            throw new IllegalStateException("대기 또는 실행 중인 Task만 취소할 수 있습니다.");
        }
        status = TaskStatus.CANCELLED;
        retryAvailableAt = null;
        updatedAt = now;
    }

    public void complete(TaskAttempt attempt, Instant completedAt) {
        if (status != TaskStatus.RUNNING || !attempt.getId().equals(currentAttemptId)
                || !attempt.getTaskId().equals(id)) {
            throw new IllegalStateException("현재 실행 중인 Attempt의 Task만 완료할 수 있습니다.");
        }
        status = TaskStatus.COMPLETED;
        updatedAt = completedAt;
    }

    public void assign(TaskAttempt attempt, Instant assignedAt) {
        if (status != TaskStatus.PENDING) {
            throw new IllegalStateException("대기 중인 Task만 할당할 수 있습니다.");
        }
        referenceAttempt(attempt);
        status = TaskStatus.RUNNING;
        retryAvailableAt = null;
        updatedAt = assignedAt;
    }

    // 순환 참조는 Task와 Attempt를 저장한 후 연결하며, DB 복합 외래 키로도 소속을 검증한다.
    public void referenceAttempt(TaskAttempt attempt) {
        if (id == null || attempt.getId() == null || !id.equals(attempt.getTaskId())) {
            throw new IllegalArgumentException("Attempt는 저장된 상태여야 하며 현재 Task에 속해야 합니다.");
        }
        currentAttemptId = attempt.getId();
    }
}
