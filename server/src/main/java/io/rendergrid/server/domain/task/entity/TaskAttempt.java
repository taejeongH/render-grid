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
    @Enumerated(EnumType.STRING)
    @Column(name = "delivery_mode", nullable = false)
    private DeliveryMode deliveryMode = DeliveryMode.PULL;
    @Column(name = "received_at")
    private Instant receivedAt;

    /** 중앙 배정은 입력만 고정하고 복구 자격은 Worker의 내구 저장 이후 수신 확인에서 바인딩한다. */
    public void initializeCentralDelivery(String fingerprint) {
        if (recoverySecretHash != null || inputFingerprint != null) throw new IllegalStateException("이미 초기화된 실행 입력입니다.");
        deliveryMode = DeliveryMode.CENTRAL_LONG_POLL;
        inputFingerprint = fingerprint;
    }

    /** 호출 서비스가 동일 비밀값의 재전송을 확인한다. 최초 자격과 최초 수신 시각은 교체하지 않는다. */
    public void bindReceipt(String secretHash, Instant now) {
        if (deliveryMode != DeliveryMode.CENTRAL_LONG_POLL || recoverySecretHash != null || receivedAt != null) {
            throw new IllegalStateException("복구 자격을 새로 바인딩할 수 없습니다.");
        }
        recoverySecretHash = secretHash;
        receivedAt = now;
    }

    @Column(name = "recovery_secret_hash")
    private String recoverySecretHash;
    @Column(name = "input_fingerprint")
    private String inputFingerprint;
    @Column(name = "stop_requested_at")
    private Instant stopRequestedAt;
    @Column(name = "stop_confirmed_at")
    private Instant stopConfirmedAt;
    @Column(name = "stop_reason")
    private String stopReason;
    @Column(name = "execution_stopped_at")
    private Instant executionStoppedAt;

    public void initializeRecovery(String secretHash, String fingerprint) {
        if (recoverySecretHash != null) throw new IllegalStateException("복구 자격은 다시 발급할 수 없습니다.");
        recoverySecretHash = secretHash;
        inputFingerprint = fingerprint;
    }

    /** 결과 채택 뒤 실행 권한을 종료하며 실제 프로세스 종료 확인은 별도로 기록한다. */
    public void requestSupersededStop(Instant now) {
        if (stopRequestedAt != null || !isActive() && status != AttemptStatus.EXPIRED) return;
        if (isActive()) expire(now);
        stopReason = "RESULT_SUPERSEDED";
        stopRequestedAt = now;
        if (executionStoppedAt != null) stopConfirmedAt = now;
    }

    public boolean isStopPending() { return stopRequestedAt != null && stopConfirmedAt == null; }

    public void confirmStop(Instant now) {
        if (stopRequestedAt == null) throw new IllegalStateException("중단 요청이 없는 실행입니다.");
        if (stopConfirmedAt == null) stopConfirmedAt = now;
        recordPhysicalStop(now);
    }

    public void recordPhysicalStop(Instant now) {
        if (executionStoppedAt == null) executionStoppedAt = now;
        if (stopRequestedAt != null && stopConfirmedAt == null) stopConfirmedAt = now;
    }
    /**
     * 활성 실행을 실패로 종료하고 수락한 실패 원인과 종료 시각을 기록한다.
     */
    public void fail(String reason, String message, Instant now) {
        if (!isActive()) throw new IllegalStateException("활성 Attempt만 실패 처리할 수 있습니다.");
        failureReason = reason;
        errorMessage = message;
        status = AttemptStatus.FAILED;
        finishedAt = now;
    }
    @Column(name = "execution_duration_millis")
    private Long executionDurationMillis;

    @Column(name = "memory_limit_bytes") private Long memoryLimitBytes;
    @Column(name = "memory_peak_bytes") private Long memoryPeakBytes;
    @Column(name = "memory_oom_count") private Long memoryOomCount;
    @Column(name = "memory_oom_kill_count") private Long memoryOomKillCount;

    /** 소유권과 멱등성을 검사한 서비스가 받은 커널 증거를 보관한다. */
    public void recordMemoryUsage(long limitBytes, long peakBytes, long oomCount, long oomKillCount) {
        memoryLimitBytes = limitBytes;
        memoryPeakBytes = peakBytes;
        memoryOomCount = oomCount;
        memoryOomKillCount = oomKillCount;
    }

    @Column(name = "process_exit_code")
    private Integer processExitCode;

    @Column(name = "execution_reported_at")
    private Instant executionReportedAt;

    /**
     * 실행 관측 정보를 기록하며 Task 결과 확정이나 실행 상태 전이는 수행하지 않는다.
     * 소유권 검증과 동일 보고의 중복 판정은 호출 서비스가 먼저 수행한다.
     */
    public void recordExecution(long durationMillis, Integer exitCode, String reason, String message, Instant now) {
        executionDurationMillis = durationMillis;
        processExitCode = exitCode;
        failureReason = reason;
        errorMessage = message;
        executionReportedAt = now;
    }

    /**
     * 실행 권한만 만료시키며 실제 프로세스 중단을 뜻하지 않는다.
     * 현재 소유권과 Lease 만료는 Job 잠금 아래 검증하며 기존 실행 진단을 보존한다.
     */
    public void expire(Instant now) {
        if (!isActive()) throw new IllegalStateException("활성 Attempt만 만료 처리할 수 있습니다.");
        status = AttemptStatus.EXPIRED;
        finishedAt = now;
    }

    /**
     * 활성 실행의 중단 확인을 취소 종료 상태와 시각으로 기록한다.
     */
    public void cancel(Instant now) {
        if (!isActive()) throw new IllegalStateException("활성 Attempt만 취소할 수 있습니다.");
        status = AttemptStatus.CANCELLED;
        finishedAt = now;
    }

    /**
     * 실행 중 Attempt를 완료하며 파일·현재 소유권 검증은 호출 서비스에 맡긴다.
     */
    public void complete(Instant now) {
        if (status != AttemptStatus.RUNNING) {
            throw new IllegalStateException("실행 중인 Attempt만 완료할 수 있습니다.");
        }
        status = AttemptStatus.COMPLETED;
        finishedAt = now;
    }

    /**
     * 할당·실행 중 상태인지를 반환하며 Lease 유효성이나 현재 Task 참조까지 보증하지 않는다.
     */
    public boolean isActive() { return status == AttemptStatus.ASSIGNED || status == AttemptStatus.RUNNING; }

    /**
     * 호출 서비스가 유효성을 검증한 만료 시각을 반영하며 자체적으로 만료 실행을 판정하지 않는다.
     */
    public void renewLease(Instant expiresAt) { leaseExpiresAt = expiresAt; }

    /**
     * 할당된 실행을 시작하고 반복 시작 보고에는 최초 시작 시각을 보존한다.
     */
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
