package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.worker.entity.Worker;
import io.rendergrid.server.domain.worker.exception.WorkerErrorCode;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TaskAssignmentService {
    private static final PageRequest FIRST_PAGE = PageRequest.of(0, 1);
    private static final int MAX_CANDIDATE_SELECTIONS = 4;

    private record ClaimDecision(boolean reselect, ClaimTaskResponse response) {
        private static final ClaimDecision RESELECT = new ClaimDecision(true, null);
        private static final ClaimDecision EMPTY = new ClaimDecision(false, null);
    }

    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final WorkerRepository workerRepository;
    private final JobService jobService;
    private final WorkerProperties workerProperties;
    private final Clock clock;
    private final TransactionTemplate claimTransaction;

    public TaskAssignmentService(JobRepository jobRepository, TaskRepository taskRepository,
                                 TaskAttemptRepository taskAttemptRepository, WorkerRepository workerRepository,
                                 JobService jobService, WorkerProperties workerProperties, Clock clock,
                                 PlatformTransactionManager transactionManager) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.workerRepository = workerRepository;
        this.jobService = jobService;
        this.workerProperties = workerProperties;
        this.clock = clock;
        this.claimTransaction = new TransactionTemplate(transactionManager);
        this.claimTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * 실행 가능한 Job의 준비된 Task 하나를 단일 슬롯 Worker에 할당한다.
     * Lock 대기 중 순서가 바뀌면 트랜잭션을 끝내고 새로 고른다. 한 트랜잭션에서 여러 Job에 Lock을 걸지 않는다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public Optional<ClaimTaskResponse> claim(long workerId) {
        for (int selection = 0; selection < MAX_CANDIDATE_SELECTIONS; selection++) {
            ClaimDecision decision = Objects.requireNonNull(claimTransaction.execute(status -> tryClaim(workerId)));
            if (!decision.reselect()) return Optional.ofNullable(decision.response());
        }
        // 경쟁이 계속돼도 한 요청에서 재선택을 반복하지 않고 다음 claim에 양보한다.
        if (!workerRepository.existsById(workerId)) throw new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND);
        return Optional.empty();
    }

    /** 선택한 Job의 순위와 프레임 상태를 다시 확인한 뒤 Worker 슬롯을 검증한다. */
    private ClaimDecision tryClaim(long workerId) {
        Long jobId = firstClaimableJobId(clock.instant());
        if (jobId == null) {
            lockWorker(workerId);
            return ClaimDecision.EMPTY;
        }
        Job job = jobRepository.findByIdForUpdate(jobId).orElse(null);
        Instant readyAt = clock.instant();
        // Lock을 기다리는 동안 다른 claim이 먼저 배정했거나 재시도 가능 시각이 지난 Job이 생길 수 있다.
        if (job == null || !isExecutable(job) || !jobId.equals(firstClaimableJobId(readyAt))) {
            return ClaimDecision.RESELECT;
        }
        Task task = taskRepository.findReadyTasks(jobId, TaskStatus.PENDING, readyAt, FIRST_PAGE)
                .stream().findFirst().orElse(null);
        if (task == null) return ClaimDecision.RESELECT;
        Worker worker = lockWorker(workerId);
        Instant now = clock.instant();
        if (!worker.canClaim(now, workerProperties.offlineThreshold())
                || !taskAttemptRepository.findCurrentActiveByWorkerId(workerId).isEmpty()
                || !taskAttemptRepository.findPendingStopsByWorkerId(workerId).isEmpty()) {
            return ClaimDecision.EMPTY;
        }
        return new ClaimDecision(false, assign(job, task, worker, now));
    }

    private Long firstClaimableJobId(Instant now) {
        return jobRepository.findClaimableJobIds(now, FIRST_PAGE).stream().findFirst().orElse(null);
    }

    private Worker lockWorker(long workerId) {
        return workerRepository.findByIdForUpdate(workerId)
                .orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND));
    }

    /** Attempt, 현재 소유권, 슬롯 점유와 다음 Job 선택에 쓸 배정 시각을 함께 확정한다. */
    private ClaimTaskResponse assign(Job job, Task task, Worker worker, Instant now) {
        TaskAttempt attempt = taskAttemptRepository.save(new TaskAttempt(task.getId(), worker.getId(),
                task.getExecutionRound(), taskAttemptRepository.findMaxAttemptNumber(task.getId()) + 1,
                AttemptStatus.ASSIGNED, now.plus(workerProperties.leaseDuration()), now, null, null, null, null));
        String recoverySecret = RecoveryCredential.issue();
        attempt.initializeRecovery(RecoveryCredential.hash(recoverySecret), RecoveryCredential.fingerprint(job, task));
        task.assign(attempt, now);
        worker.occupySlot();
        job.recordAssignment(now);
        jobService.aggregateJobStatus(job.getId());
        return new ClaimTaskResponse(task.getId(), attempt.getId(), attempt.getLeaseExpiresAt(),
                job.getProjectId(), job.getBlendFilePath(), job.getSceneName(), task.getFrameNumber(),
                "CYCLES", "CPU", recoverySecret, attempt.getInputFingerprint(), task.getExecutionRound());
    }

    /**
     * Job 다음 Worker 순서로 잠그고 현재 소유권과 유효한 Lease를 확인해 실행 시작을 기록한다.
     * 만료 시각과 같은 서버 시각은 거부하며, 이미 시작한 Attempt는 최초 시작 시각을 유지한다.
     */
    @Transactional
    public void start(long attemptId, long workerId) {
        List<Long> jobIds = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobIds.isEmpty()) throw invalidOwnership();
        Job job = jobRepository.findByIdForUpdate(jobIds.getFirst()).orElseThrow(this::invalidOwnership);
        workerRepository.findByIdForUpdate(workerId).orElseThrow(this::invalidOwnership);
        TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElseThrow(this::invalidOwnership);
        Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow(this::invalidOwnership);
        Instant now = clock.instant();
        if (!isExecutable(job) || !attempt.getWorkerId().equals(workerId)
                || !Long.valueOf(attemptId).equals(task.getCurrentAttemptId()) || task.getStatus() != TaskStatus.RUNNING
                || !attempt.isActive() || !attempt.getLeaseExpiresAt().isAfter(now)) {
            throw invalidOwnership();
        }
        attempt.start(now);
    }

    /**
     * 취소 요청이나 종료가 확정된 Job에는 새 할당과 시작을 허용하지 않는다.
     */
    private boolean isExecutable(Job job) {
        return job.getStatus() == JobStatus.PENDING || job.getStatus() == JobStatus.RUNNING;
    }

    private BusinessException invalidOwnership() {
        return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID);
    }
}
