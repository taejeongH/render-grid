package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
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

    public TaskAssignmentService(JobRepository jobRepository, TaskRepository taskRepository,
                                 TaskAttemptRepository taskAttemptRepository, WorkerRepository workerRepository,
                                 JobService jobService, WorkerProperties workerProperties, Clock clock) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.workerRepository = workerRepository;
        this.jobService = jobService;
        this.workerProperties = workerProperties;
        this.clock = clock;
    }

    @Transactional
    public Optional<ClaimTaskResponse> claim(long workerId) {
        // 후보 식별자만 먼저 조회하고 Job ID 오름차순으로 잠근 뒤 상태를 다시 확인한다.
        Job selectedJob = null;
        Task selectedTask = null;
        for (Long jobId : jobRepository.findClaimableJobIds()) {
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
                || !taskAttemptRepository.findCurrentActiveByWorkerId(workerId).isEmpty()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        TaskAttempt attempt = taskAttemptRepository.save(new TaskAttempt(selectedTask.getId(), workerId,
                selectedTask.getExecutionRound(), taskAttemptRepository.findMaxAttemptNumber(selectedTask.getId()) + 1,
                AttemptStatus.ASSIGNED, now.plus(workerProperties.leaseDuration()), now, null, null, null, null));
        selectedTask.assign(attempt, now);
        worker.occupySlot();
        jobService.aggregateJobStatus(selectedJob.getId());
        return Optional.of(new ClaimTaskResponse(selectedTask.getId(), attempt.getId(), attempt.getLeaseExpiresAt(),
                selectedJob.getProjectId(), selectedJob.getBlendFilePath(), selectedJob.getSceneName(),
                selectedTask.getFrameNumber(), "CYCLES", "CPU"));
    }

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

    private boolean isExecutable(Job job) {
        return job.getStatus() == JobStatus.PENDING || job.getStatus() == JobStatus.RUNNING;
    }

    private BusinessException invalidOwnership() {
        return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID);
    }
}
