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
import io.rendergrid.server.domain.task.dto.MemoryUsage;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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
    private final WorkerRepository workerRepository;
    private final WorkerProperties workerProperties;
    private final ProjectRepository projectRepository;

    public TaskFailureService(JobRepository jobRepository, TaskRepository taskRepository,
                              TaskAttemptRepository taskAttemptRepository, JobService jobService, Clock clock,
                              WorkerRepository workerRepository, WorkerProperties workerProperties, ProjectRepository projectRepository) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.jobService = jobService;
        this.clock = clock;
        this.workerRepository = workerRepository;
        this.workerProperties = workerProperties;
        this.projectRepository = projectRepository;
    }

    /**
     * 현재 Worker의 실패를 Job 잠금 아래 확정하고 재시도 예약 또는 최종 실패를 반영한다.
     * 같은 현재 Attempt의 동일 실패 재전송은 종료 후에도 성공하되 예산과 최초 종료 시각은 유지한다.
     * 영구 오류는 재시도하지 않고 그 외에는 10·20·40초에 0~20% jitter를 더한다.
     * 집계가 끝난 시점에도 Lease가 유효해야 변경을 커밋하며 Worker 슬롯은 후속 Heartbeat가 보고한다.
     */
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
            // 종료 후 재전송은 유효 Lease를 다시 요구하지 않되 최초 실패와 같아야 한다.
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
        Instant availableAt = TaskRetryPolicy.availableAt(task.getRetryCount(), now);
        boolean retryable = !PERMANENT_FAILURES.contains(request.failureReason());
        if ("MEMORY_LIMIT_EXCEEDED".equals(request.failureReason())) {
            // 실패한 예산을 실제로 등록한 Worker인지 확인하고 더 큰 예산에서만 재시도한다.
            var worker = workerRepository.findById(workerId).orElseThrow(this::invalidOwnership);
            if (!Objects.equals(worker.getRenderMemoryLimitBytes(), request.memoryUsage().limitBytes())) throw invalidOwnership();
            task.requireLargerRenderBudget(request.memoryUsage().limitBytes());
            retryable = hasLargerWorker(task, now);
        }
        if (request.memoryUsage() != null) request.memoryUsage().recordOn(attempt);
        attempt.fail(request.failureReason(), request.errorMessage(), now);
        task.fail(retryable, now, availableAt);
        jobService.aggregateJobStatus(job.getId());
        // 집계 중 만료되었다면 Attempt 종료와 재시도 예산·예약도 같은 트랜잭션에서 롤백한다.
        if (!attempt.getLeaseExpiresAt().isAfter(clock.instant())) throw invalidOwnership();
    }

    /**
     * 실패·부분 완료 Job의 최종 실패 Task만 새 실행 주기로 되돌린다.
     * 성공 결과와 이전 Attempt 이력은 보존하고 현재 참조·자동 재시도 예산·예약을 초기화한다.
     */
    @Transactional
    public void retry(long jobId) {
        long projectId = jobRepository.findProjectId(jobId).orElseThrow(() -> new BusinessException(JobErrorCode.JOB_NOT_FOUND));
        projectRepository.findByIdForUpdate(projectId).orElseThrow(() -> new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND)).requireActive();
        Job job = jobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() -> new BusinessException(JobErrorCode.JOB_NOT_FOUND));
        if (job.getStatus() != JobStatus.FAILED && job.getStatus() != JobStatus.PARTIALLY_COMPLETED) {
            throw new BusinessException(JobErrorCode.JOB_RETRY_NOT_ALLOWED);
        }
        List<Task> failedTasks = taskRepository.findByJobIdAndStatus(jobId, TaskStatus.FAILED);
        if (failedTasks.isEmpty()) throw new BusinessException(JobErrorCode.JOB_RETRY_NOT_ALLOWED);
        Instant now = clock.instant();
        if (failedTasks.stream().anyMatch(task -> task.getMinimumRenderBudgetBytes() != null && !hasLargerWorker(task, now))) {
            throw new BusinessException(JobErrorCode.JOB_RETRY_NOT_ALLOWED);
        }
        failedTasks.forEach(task -> task.retry(now));
        jobService.aggregateJobStatus(jobId);
    }

    /**
     * 이미 보관한 진단과 다른 실패 요청으로 최초 오류 정보가 덮어써지는 것을 막는다.
     */
    private void requireSameFailure(TaskAttempt attempt, FailAttemptRequest request) {
        if (!Objects.equals(attempt.getFailureReason(), request.failureReason())
                || !Objects.equals(attempt.getErrorMessage(), request.errorMessage())
                || !Objects.equals(MemoryUsage.from(attempt), request.memoryUsage())) {
            throw new BusinessException(TaskErrorCode.TASK_EXECUTION_REPORT_CONFLICT);
        }
    }

    /** BUSY 상태라도 생존 중인 대용량 Worker는 이후 빈 슬롯에서 재시도할 수 있다. */
    private boolean hasLargerWorker(Task task, Instant now) {
        return workerRepository.existsLargerRenderWorker(task.getMinimumRenderBudgetBytes(), now.minus(workerProperties.offlineThreshold()));
    }

    private BusinessException invalidOwnership() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
}
