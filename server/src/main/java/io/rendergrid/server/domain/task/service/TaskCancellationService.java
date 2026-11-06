package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskCancellationService {
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final JobService jobService;
    private final Clock clock;

    public TaskCancellationService(JobRepository jobRepository, TaskRepository taskRepository,
            TaskAttemptRepository taskAttemptRepository, JobService jobService, Clock clock) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.jobService = jobService;
        this.clock = clock;
    }

    /**
     * Job 잠금 아래 취소를 요청해 신규 할당을 막고 대기 Task를 즉시 취소한다.
     * 실행 중인 Task는 Worker의 중단 확인을 기다리며 완료 결과와 종료된 Attempt 이력은 유지한다.
     * 반복 취소 요청은 기존 취소 상태를 유지한다.
     */
    @Transactional
    public void cancel(long jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId)
                .orElseThrow(() -> new BusinessException(JobErrorCode.JOB_NOT_FOUND));
        if (job.getStatus() == JobStatus.CANCELLING || job.getStatus() == JobStatus.CANCELLED) return;
        if (job.getStatus() != JobStatus.PENDING && job.getStatus() != JobStatus.RUNNING) {
            throw new BusinessException(JobErrorCode.JOB_CANCEL_NOT_ALLOWED);
        }
        job.requestCancellation();
        Instant now = clock.instant();
        // 재시도 대기 Task도 취소하되 종료된 Attempt의 실패 이력은 보존한다.
        taskRepository.findByJobIdAndStatus(jobId, TaskStatus.PENDING).forEach(task -> task.cancel(now));
        jobService.aggregateJobStatus(jobId);
    }

    /**
     * 같은 Worker와 현재 Attempt의 중단 확인을 받아 Task·Attempt 취소와 Job 집계를 함께 확정한다.
     * 중단 확인은 실행 권한 갱신이 아니므로 Lease가 만료되어도 허용한다.
     * 이미 수락한 확인과 만료 취소 복구 뒤의 늦은 확인은 최초 상태와 종료 시각을 유지한다.
     * 교체된 Attempt나 취소 문맥이 아닌 요청은 거부한다.
     */
    @Transactional
    public String confirm(long attemptId, long workerId) {
        List<Long> jobIds = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobIds.isEmpty()) throw invalidOwnership();
        Job job = jobRepository.findByIdForUpdate(jobIds.getFirst()).orElseThrow(this::invalidOwnership);
        TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElseThrow(this::invalidOwnership);
        Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow(this::invalidOwnership);
        if (!attempt.getWorkerId().equals(workerId)) throw invalidOwnership();
        if (attempt.getStopRequestedAt() != null) {
            attempt.confirmStop(clock.instant());
            return "ALREADY_COMPLETED";
        }
        if (!Long.valueOf(attemptId).equals(task.getCurrentAttemptId())) {
            throw invalidOwnership();
        }
        if ((attempt.getStatus() == AttemptStatus.CANCELLED || attempt.getStatus() == AttemptStatus.EXPIRED)
                && task.getStatus() == TaskStatus.CANCELLED
                && (job.getStatus() == JobStatus.CANCELLING || job.getStatus() == JobStatus.CANCELLED)) return "CANCELLED";
        if (job.getStatus() != JobStatus.CANCELLING || task.getStatus() != TaskStatus.RUNNING || !attempt.isActive()) {
            throw invalidOwnership();
        }
        // Lease 만료는 중단 확인을 막지 않으며 Lease 자체도 갱신하지 않는다.
        Instant now = clock.instant();
        attempt.cancel(now);
        task.cancel(now);
        jobService.aggregateJobStatus(job.getId());
        return "CANCELLED";
    }

    private BusinessException invalidOwnership() {
        return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID);
    }
}
