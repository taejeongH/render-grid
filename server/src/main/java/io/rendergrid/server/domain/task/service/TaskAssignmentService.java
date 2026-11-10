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
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.data.domain.PageRequest;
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
    private final RenderTimeClaimPolicy renderTimeClaimPolicy;
    private final boolean experimentalRenderTimeClaim;

    public TaskAssignmentService(JobRepository jobRepository, TaskRepository taskRepository,
                                 TaskAttemptRepository taskAttemptRepository, WorkerRepository workerRepository,
                                 JobService jobService, WorkerProperties workerProperties, Clock clock,
                                 RenderTimeClaimPolicy renderTimeClaimPolicy,
                                 @Value("${rendergrid.scheduler.experimental-render-time-claim:false}")
                                 boolean experimentalRenderTimeClaim) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.workerRepository = workerRepository;
        this.jobService = jobService;
        this.workerProperties = workerProperties;
        this.clock = clock;
        this.renderTimeClaimPolicy = renderTimeClaimPolicy;
        this.experimentalRenderTimeClaim = experimentalRenderTimeClaim;
    }

    /**
     * 실행 가능한 Job의 준비된 Task 하나를 단일 슬롯 Worker에 할당한다.
     * Job ID 순서로 잠근 뒤 Worker를 잠그고, 재시도 예약 시각·Heartbeat 신선도·기존 활성 실행을 검사한다.
     * Attempt 저장, 현재 참조 연결, 슬롯 점유와 Job 집계는 한 트랜잭션에서 확정한다.
     * 할당 응답이 유실되어 재요청하더라도 기존 활성 Attempt가 있으면 추가 할당하지 않는다.
     */
    @Transactional
    public Optional<ClaimTaskResponse> claim(long workerId) {
        // 실험 정책은 후보 하나만 고른다. 상태와 준비 프레임은 기존 잠금 아래 다시 검사한다.
        List<Long> candidateJobIds = experimentalRenderTimeClaim
                ? Optional.ofNullable(renderTimeClaimPolicy.selectJob(workerId, clock.instant())).stream().toList()
                : jobRepository.findClaimableJobIds();
        Job selectedJob = null;
        Task selectedTask = null;
        for (Long jobId : candidateJobIds) {
            Job job = jobRepository.findByIdForUpdate(jobId).orElse(null);
            if (job == null || !isExecutable(job)) continue;
            Task task = taskRepository.findReadyTasks(jobId, TaskStatus.PENDING, clock.instant(), PageRequest.of(0, 1))
                    .stream().findFirst().orElse(null);
            if (task != null) {
                selectedJob = job;
                selectedTask = task;
                break;
            }
        }
        Worker worker = workerRepository.findByIdForUpdate(workerId)
                .orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND));
        if (selectedTask == null || !worker.canClaim(clock.instant(), workerProperties.offlineThreshold())
                || !taskAttemptRepository.findCurrentActiveByWorkerId(workerId).isEmpty()
                || !taskAttemptRepository.findPendingStopsByWorkerId(workerId).isEmpty()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        TaskAttempt attempt = taskAttemptRepository.save(new TaskAttempt(selectedTask.getId(), workerId,
                selectedTask.getExecutionRound(), taskAttemptRepository.findMaxAttemptNumber(selectedTask.getId()) + 1,
                AttemptStatus.ASSIGNED, now.plus(workerProperties.leaseDuration()), now, null, null, null, null));
        String recoverySecret = RecoveryCredential.issue();
        attempt.initializeRecovery(RecoveryCredential.hash(recoverySecret), RecoveryCredential.fingerprint(selectedJob, selectedTask));
        selectedTask.assign(attempt, now);
        worker.occupySlot();
        jobService.aggregateJobStatus(selectedJob.getId());
        return Optional.of(new ClaimTaskResponse(selectedTask.getId(), attempt.getId(), attempt.getLeaseExpiresAt(),
                selectedJob.getProjectId(), selectedJob.getBlendFilePath(), selectedJob.getSceneName(),
                selectedTask.getFrameNumber(), "CYCLES", "CPU", recoverySecret, attempt.getInputFingerprint(), selectedTask.getExecutionRound()));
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
