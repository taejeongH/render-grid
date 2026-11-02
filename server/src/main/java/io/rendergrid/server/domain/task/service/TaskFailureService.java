package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.task.dto.FailAttemptRequest;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskFailureService {
    private static final Set<String> PERMANENT_FAILURES = Set.of("SCENE_NOT_FOUND", "OUTPUT_FORMAT_UNSUPPORTED",
            "ASSET_MISSING", "ASSET_EXTERNAL", "PROJECT_INVALID", "BLENDER_EXECUTABLE_INVALID");
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final JobService jobService;
    private final Clock clock;

    public TaskFailureService(JobRepository jobRepository, TaskRepository taskRepository,
                              TaskAttemptRepository taskAttemptRepository, JobService jobService, Clock clock) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.jobService = jobService;
        this.clock = clock;
    }

    @Transactional
    public void fail(long attemptId, long workerId, FailAttemptRequest request) {
        List<Long> jobIds = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobIds.isEmpty()) throw invalidOwnership();
        Job job = jobRepository.findByIdForUpdate(jobIds.getFirst()).orElseThrow(this::invalidOwnership);
        TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElseThrow(this::invalidOwnership);
        Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow(this::invalidOwnership);
        if (!attempt.getWorkerId().equals(workerId) || !Long.valueOf(attemptId).equals(task.getCurrentAttemptId())) {
            throw invalidOwnership();
        }
        if (attempt.getStatus() == AttemptStatus.FAILED) {
            requireSameFailure(attempt, request);
            return;
        }
        Instant now = clock.instant();
        if (job.getStatus() != JobStatus.RUNNING || task.getStatus() != TaskStatus.RUNNING || !attempt.isActive()
                || !attempt.getLeaseExpiresAt().isAfter(now) || request.failureReason().equals("EXECUTION_INTERRUPTED")) {
            throw invalidOwnership();
        }
        // 실행 관측 정보가 이미 있으면 같은 원인만 수락해 기존 진단을 보존한다.
        if (attempt.getExecutionReportedAt() != null) requireSameFailure(attempt, request);
        long baseMillis = 10_000L << Math.min(task.getRetryCount(), 2);
        Instant availableAt = now.plusMillis(baseMillis + ThreadLocalRandom.current().nextLong(baseMillis / 5 + 1));
        attempt.fail(request.failureReason(), request.errorMessage(), now);
        task.fail(!PERMANENT_FAILURES.contains(request.failureReason()), now, availableAt);
        jobService.aggregateJobStatus(job.getId());
        if (!attempt.getLeaseExpiresAt().isAfter(clock.instant())) throw invalidOwnership();
    }

    @Transactional
    public void retry(long jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() -> new BusinessException(JobErrorCode.JOB_NOT_FOUND));
        if (job.getStatus() != JobStatus.FAILED && job.getStatus() != JobStatus.PARTIALLY_COMPLETED) {
            throw new BusinessException(JobErrorCode.JOB_RETRY_NOT_ALLOWED);
        }
        List<Task> failedTasks = taskRepository.findByJobIdAndStatus(jobId, TaskStatus.FAILED);
        if (failedTasks.isEmpty()) throw new BusinessException(JobErrorCode.JOB_RETRY_NOT_ALLOWED);
        Instant now = clock.instant();
        failedTasks.forEach(task -> task.retry(now));
        jobService.aggregateJobStatus(jobId);
    }

    private void requireSameFailure(TaskAttempt attempt, FailAttemptRequest request) {
        if (!Objects.equals(attempt.getFailureReason(), request.failureReason())
                || !Objects.equals(attempt.getErrorMessage(), request.errorMessage())) {
            throw new BusinessException(TaskErrorCode.TASK_EXECUTION_REPORT_CONFLICT);
        }
    }

    private BusinessException invalidOwnership() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
}
