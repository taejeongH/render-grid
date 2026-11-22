package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.SchedulingProperties.Mode;
import io.rendergrid.server.common.config.TestPerformanceEvents;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.DeliveryMode;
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
import java.util.Optional;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Comparator;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskAssignmentService {
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final WorkerRepository workerRepository;
    private final JobService jobService;
    private final WorkerProperties workerProperties;
    private final Clock clock;
    private final TaskSelectionService taskSelectionService;
    private final SchedulingProperties schedulingProperties;
    private final TaskReceiveService taskReceiveService;

    public TaskAssignmentService(JobRepository jobRepository, TaskRepository taskRepository,
                                 TaskAttemptRepository taskAttemptRepository, WorkerRepository workerRepository,
                                 JobService jobService, WorkerProperties workerProperties, Clock clock,
                                 TaskSelectionService taskSelectionService, SchedulingProperties schedulingProperties,
                                 TaskReceiveService taskReceiveService) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.workerRepository = workerRepository;
        this.jobService = jobService;
        this.workerProperties = workerProperties;
        this.clock = clock;
        this.taskSelectionService = taskSelectionService;
        this.schedulingProperties = schedulingProperties;
        this.taskReceiveService = taskReceiveService;
    }

    /**
     * 실행 가능한 Job의 준비된 Task 하나를 단일 슬롯 Worker에 할당한다.
     * Job ID 순서로 잠근 뒤 Worker를 잠그고, 재시도 예약 시각·Heartbeat 신선도·기존 활성 실행을 검사한다.
     * Attempt 저장, 현재 참조 연결, 슬롯 점유와 Job 집계는 한 트랜잭션에서 확정한다.
     * 할당 응답이 유실되어 재요청하더라도 기존 활성 Attempt가 있으면 추가 할당하지 않는다.
     */
    @Transactional
    public Optional<ClaimTaskResponse> claim(long workerId) {
        requireMode(Mode.PULL);
        Optional<TaskSelectionService.SelectedTask> selectedTask = taskSelectionService.selectForAssignment(List.of(workerId));
        Worker worker = workerRepository.findByIdForUpdate(workerId)
                .orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND));
        if (selectedTask.isEmpty() || !worker.supportsRenderBudget(selectedTask.get().task().getMinimumRenderBudgetBytes())
                || !worker.canClaim(clock.instant(), workerProperties.offlineThreshold())
                || !taskAttemptRepository.findCurrentActiveByWorkerId(workerId).isEmpty()
                || !taskAttemptRepository.findPendingStopsByWorkerId(workerId).isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(assign(selectedTask.get(), worker, workerId, clock.instant()));
    }

    public record AssignedDelivery(long workerId, UUID requestId, ReceiveTaskResponse response) {}

    /**
     * FIFO Task의 Job Lock을 먼저 확보한 뒤 수신 준비 Worker를 고른다. 기본 Fastest와 TEST 요청 순서 비교가 같은 확정 경로를 쓴다.
     * DB 후보와 요청 세대는 Worker Lock 아래 다시 검사하고 연결이 확정 전에 사라지면 롤백한다.
     * 커밋 이후 전달은 호출자가 수행한다. 응답 전송 중에는 DB Lock을 유지하지 않는다.
     */
    @Transactional
    public Optional<AssignedDelivery> assignNext() {
        requireMode(Mode.CENTRAL_LONG_POLL);
        // 메모리상의 빈 수신자 확인일 뿐이다. 실제 후보는 Job Lock 이후 다시 수집한다.
        var initialTargets = taskReceiveService.readyRequests();
        if (initialTargets.isEmpty()) return Optional.empty();
        var selectedTask = taskSelectionService.selectForAssignment(initialTargets.keySet());
        if (selectedTask.isEmpty()) return Optional.empty();
        var targets = taskReceiveService.readyRequests();
        if (targets.isEmpty()) return Optional.empty();
        var candidates = new ArrayList<>(workerRepository.findReadyWorkers(targets.keySet(), clock.instant().minus(workerProperties.offlineThreshold())));
        if (schedulingProperties.workerSelection() == SchedulingProperties.WorkerSelection.RECEIVE_ORDER) {
            var requestOrder = new ArrayList<>(targets.keySet());
            candidates.sort(Comparator.comparingInt(candidate -> requestOrder.indexOf(candidate.getWorkerId())));
        }
        for (var candidate : candidates) {
            long workerId = candidate.getWorkerId();
            Worker worker = workerRepository.findByIdForUpdate(workerId).orElse(null);
            UUID requestId = targets.get(workerId);
            if (worker == null || !worker.supportsRenderBudget(selectedTask.get().task().getMinimumRenderBudgetBytes())
                    || !worker.canClaim(clock.instant(), workerProperties.offlineThreshold())
                    || !candidate.getIdleSince().equals(worker.getIdleSince())
                    || !taskReceiveService.isReady(workerId, requestId)
                    || !taskAttemptRepository.findCurrentActiveByWorkerId(workerId).isEmpty()
                    || !taskAttemptRepository.findPendingStopsByWorkerId(workerId).isEmpty()) continue;
            ClaimTaskResponse response = assign(selectedTask.get(), worker, workerId, clock.instant());
            if (TestPerformanceEvents.enabled()) {
                TestPerformanceEvents.record("selection", "attemptId", response.attemptId(), "workerId", workerId,
                        "order", schedulingProperties.workerSelection().name(), "candidates", candidates.stream().map(WorkerRepository.ReadyWorker::getWorkerId).toList());
            }
            if (!taskReceiveService.isReady(workerId, requestId)) {
                throw new BusinessException(TaskErrorCode.TASK_RECEIVE_NOT_READY);
            }
            return Optional.of(new AssignedDelivery(workerId, requestId, ReceiveTaskResponse.from(response)));
        }
        return Optional.empty();
    }

    private void requireMode(Mode expected) {
        if (schedulingProperties.assignmentMode() != expected) {
            throw new BusinessException(TaskErrorCode.TASK_ASSIGNMENT_MODE_MISMATCH);
        }
    }

    /**
     * 선택 중 유지한 Job Lock과 이후 획득한 Worker Lock 아래 실행 권한과 슬롯을 함께 확정한다.
     * claim의 트랜잭션을 사용해 집계 실패 시 Attempt와 슬롯 변경도 롤백한다.
     */
    private ClaimTaskResponse assign(TaskSelectionService.SelectedTask selection, Worker worker, long workerId, Instant now) {
        Job selectedJob = selection.job();
        Task selectedTask = selection.task();
        TaskAttempt attempt = taskAttemptRepository.save(new TaskAttempt(selectedTask.getId(), workerId,
                selectedTask.getExecutionRound(), taskAttemptRepository.findMaxAttemptNumber(selectedTask.getId()) + 1,
                AttemptStatus.ASSIGNED, now.plus(workerProperties.leaseDuration()), now, null, null, null, null));
        if (TestPerformanceEvents.enabled()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    TestPerformanceEvents.record("assignment_committed", "attemptId", attempt.getId(), "workerId", workerId,
                            "jobId", selectedJob.getId(), "taskId", selectedTask.getId());
                }
            });
        }
        String recoverySecret = null;
        if (schedulingProperties.assignmentMode() == Mode.CENTRAL_LONG_POLL) {
            attempt.initializeCentralDelivery(RecoveryCredential.fingerprint(selectedJob, selectedTask));
        } else {
            recoverySecret = RecoveryCredential.issue();
            attempt.initializeRecovery(RecoveryCredential.hash(recoverySecret), RecoveryCredential.fingerprint(selectedJob, selectedTask));
        }
        selectedTask.assign(attempt, now);
        worker.occupySlot();
        jobService.aggregateJobStatus(selectedJob.getId());
        return new ClaimTaskResponse(selectedTask.getId(), attempt.getId(), attempt.getLeaseExpiresAt(),
                selectedJob.getProjectId(), selectedJob.getBlendFilePath(), selectedJob.getSceneName(),
                selectedTask.getFrameNumber(), "CYCLES", "CPU", recoverySecret, attempt.getInputFingerprint(), selectedTask.getExecutionRound());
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
                || !attempt.isActive() || !attempt.getLeaseExpiresAt().isAfter(now)
                || attempt.getDeliveryMode() == DeliveryMode.CENTRAL_LONG_POLL && attempt.getReceivedAt() == null) {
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
