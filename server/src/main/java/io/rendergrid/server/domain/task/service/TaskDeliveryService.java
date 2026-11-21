package io.rendergrid.server.domain.task.service;
import io.rendergrid.server.common.config.TestPerformanceEvents;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.domain.task.dto.ReceiveConfirmationRequest;
import io.rendergrid.server.domain.task.entity.*;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import io.rendergrid.server.domain.worker.exception.WorkerErrorCode;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskDeliveryService {
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final WorkerRepository workerRepository;
    private final Clock clock;

    public TaskDeliveryService(JobRepository jobRepository, TaskRepository taskRepository,
            TaskAttemptRepository taskAttemptRepository, WorkerRepository workerRepository, Clock clock) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.workerRepository = workerRepository;
        this.clock = clock;
    }

    /** DB의 현재 중앙 ASSIGNED만 재구성한다. 슬롯 0도 재전달 가능하며 새 Attempt나 Lease를 만들지 않는다. */
    @Transactional
    public Optional<ReceiveTaskResponse> current(long workerId) {
        List<Long> jobIds = taskAttemptRepository.findCurrentActiveJobIdsByWorkerId(workerId);
        for (long jobId : jobIds) jobRepository.findByIdForUpdate(jobId);
        workerRepository.findByIdForUpdate(workerId).orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND));
        var currentAttempts = taskAttemptRepository.findCurrentActiveByWorkerId(workerId);
        if (currentAttempts.isEmpty()) return Optional.empty();
        if (currentAttempts.size() != 1 || !taskAttemptRepository.findPendingStopsByWorkerId(workerId).isEmpty()) throw unavailable();
        TaskAttempt attempt = currentAttempts.getFirst();
        Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow(this::unavailable);
        // 최초 식별자 조회 뒤 새 배정이 생겼다면 Job Lock 순서를 뒤집지 않고 다음 수신에서 재조회한다.
        if (!jobIds.contains(task.getJobId())) throw unavailable();
        Job job = jobRepository.findById(task.getJobId()).orElseThrow(this::unavailable);
        if (!valid(job, task, attempt, workerId) || attempt.getDeliveryMode() != DeliveryMode.CENTRAL_LONG_POLL
                || attempt.getStatus() != AttemptStatus.ASSIGNED) throw unavailable();
        return Optional.of(new ReceiveTaskResponse(task.getId(), attempt.getId(), attempt.getLeaseExpiresAt(), job.getProjectId(),
                job.getBlendFilePath(), job.getSceneName(), task.getFrameNumber(), "CYCLES", "CPU", attempt.getInputFingerprint(), task.getExecutionRound()));
    }

    /** Worker가 먼저 저장한 비밀값을 Job → Worker Lock 아래 한 번만 바인딩한다. 응답 유실은 같은 값으로 확인한다. */
    @Transactional
    public void confirm(long attemptId, long workerId, String secret, ReceiveConfirmationRequest request) {
        if (secret == null || !secret.matches("[A-Za-z0-9_-]{43}")) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        var jobIds = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobIds.isEmpty()) throw unavailable();
        Job job = jobRepository.findByIdForUpdate(jobIds.getFirst()).orElseThrow(this::unavailable);
        workerRepository.findByIdForUpdate(workerId).orElseThrow(this::unavailable);
        TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElseThrow(this::unavailable);
        Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow(this::unavailable);
        if (!valid(job, task, attempt, workerId) || attempt.getDeliveryMode() != DeliveryMode.CENTRAL_LONG_POLL
                || request.executionRound() != task.getExecutionRound()
                || !request.inputFingerprint().equals(attempt.getInputFingerprint())) throw unavailable();
        if (attempt.getReceivedAt() != null) {
            if (!RecoveryCredential.matches(secret, attempt.getRecoverySecretHash())) throw unavailable();
        } else {
            if (attempt.getStatus() != AttemptStatus.ASSIGNED) throw unavailable();
            attempt.bindReceipt(RecoveryCredential.hash(secret), clock.instant());
        }
        taskAttemptRepository.flush();
        if (!valid(job, task, attempt, workerId)) throw unavailable();
        if (TestPerformanceEvents.enabled()) TestPerformanceEvents.afterCommit("receipt_committed", "attemptId", attemptId, "workerId", workerId);
    }

    private boolean valid(Job job, Task task, TaskAttempt attempt, long workerId) {
        return (job.getStatus() == JobStatus.PENDING || job.getStatus() == JobStatus.RUNNING)
                && task.getStatus() == TaskStatus.RUNNING && attempt.isActive()
                && attempt.getWorkerId().equals(workerId) && attempt.getId().equals(task.getCurrentAttemptId())
                && attempt.getExecutionRound() == task.getExecutionRound() && attempt.getLeaseExpiresAt().isAfter(clock.instant());
    }

    private BusinessException unavailable() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
}
