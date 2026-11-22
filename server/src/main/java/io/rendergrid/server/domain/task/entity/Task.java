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
    /** 서버의 별도 후보 심사 후 결과만 채택하며 이전 실행 권한이나 참조는 부활시키지 않는다. */
    public void adoptResult(Instant now) {
        if (status != TaskStatus.PENDING && status != TaskStatus.RUNNING && status != TaskStatus.FAILED) {
            throw new IllegalStateException("결과 후보를 채택할 수 없는 Task 상태입니다.");
        }
        status = TaskStatus.COMPLETED;
        retryAvailableAt = null;
        updatedAt = now;
    }
    @Column(name = "retry_available_at")
    private Instant retryAvailableAt;

    @Column(name = "minimum_render_budget_bytes")
    private Long minimumRenderBudgetBytes;

    /** 실패한 상한보다 큰 예산만 허용한다. 정확한 필요 메모리를 추정하는 값은 아니다. */
    public void requireLargerRenderBudget(long failedLimitBytes) {
        if (failedLimitBytes < 1 || failedLimitBytes == Long.MAX_VALUE) throw new IllegalArgumentException("메모리 상한이 유효하지 않습니다.");
        long lowerBound = failedLimitBytes + 1;
        minimumRenderBudgetBytes = minimumRenderBudgetBytes == null ? lowerBound : Math.max(minimumRenderBudgetBytes, lowerBound);
    }

    /**
     * 실행 중 Task에 한해 현재 주기의 자동 재시도 예산을 최대 3회 소비하고 예약하거나 최종 실패로 전환한다.
     * 종료 Attempt의 현재 참조는 유지해 같은 실패 재전송을 식별한다.
     */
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

    /**
     * 최종 실패 Task의 실행 주기를 증가시키고 재시도 예산과 현재 참조를 초기화한다.
     * 기존 Attempt 행은 변경하지 않아 이전 주기의 이력을 보존한다.
     */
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

    /**
     * 대기·실행 Task를 취소하고 남은 자동 재시도 예약을 제거한다.
     */
    public void cancel(Instant now) {
        if (status != TaskStatus.PENDING && status != TaskStatus.RUNNING) {
            throw new IllegalStateException("대기 또는 실행 중인 Task만 취소할 수 있습니다.");
        }
        status = TaskStatus.CANCELLED;
        retryAvailableAt = null;
        updatedAt = now;
    }

    /**
     * 현재 참조가 같은 소속 Attempt인지 검사하고 Task를 완료한다.
     * 파일 검증과 Lease 확인은 호출 서비스가 담당하며 이 메서드는 결과 파일을 확인하지 않는다.
     */
    public void complete(TaskAttempt attempt, Instant completedAt) {
        if (status != TaskStatus.RUNNING || !attempt.getId().equals(currentAttemptId)
                || !attempt.getTaskId().equals(id)) {
            throw new IllegalStateException("현재 실행 중인 Attempt의 Task만 완료할 수 있습니다.");
        }
        status = TaskStatus.COMPLETED;
        updatedAt = completedAt;
    }

    /**
     * 대기 Task에 저장된 Attempt를 연결하고 실행 상태로 전환하며 재시도 예약을 소비한다.
     * 예약 시각과 소유권 생성의 직렬화는 호출 서비스가 Job 잠금 아래 담당한다.
     */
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
    /**
     * 저장된 같은 Task 소속 Attempt만 현재 참조로 연결해 순환 참조를 완성한다.
     */
    public void referenceAttempt(TaskAttempt attempt) {
        if (id == null || attempt.getId() == null || !id.equals(attempt.getTaskId())) {
            throw new IllegalArgumentException("Attempt는 저장된 상태여야 하며 현재 Task에 속해야 합니다.");
        }
        currentAttemptId = attempt.getId();
    }
}
