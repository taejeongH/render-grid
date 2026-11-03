package io.rendergrid.server.domain.worker.service;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.worker.dto.*;
import io.rendergrid.server.domain.worker.entity.Worker;
import io.rendergrid.server.domain.worker.entity.WorkerStatus;
import io.rendergrid.server.domain.worker.exception.WorkerErrorCode;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WorkerService {
    private final WorkerRepository workerRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final JobRepository jobRepository;
    private final WorkerProperties workerProperties;
    private final Clock clock;

    public WorkerService(WorkerRepository workerRepository, TaskRepository taskRepository,
                         TaskAttemptRepository taskAttemptRepository, JobRepository jobRepository,
                         WorkerProperties workerProperties, Clock clock) {
        this.workerRepository = workerRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.jobRepository = jobRepository;
        this.workerProperties = workerProperties;
        this.clock = clock;
    }

    @Transactional
    public long register(RegisterWorkerRequest request) {
        return workerRepository.save(new Worker(request.name(), WorkerStatus.IDLE, request.cpuCores(),
                request.memoryBytes(), null, clock.instant())).getId();
    }

    @Transactional
    public HeartbeatResponse heartbeat(long workerId, HeartbeatRequest request) {
        // 식별자만 먼저 조회하고 Job → Worker 순서로 잠근 뒤 변경할 상태를 읽는다.
        Map<Long, Job> jobs = new HashMap<>();
        Set<Long> jobIds = new TreeSet<>(taskAttemptRepository.findCurrentActiveJobIdsByWorkerId(workerId));
        if (!request.activeAttemptIds().isEmpty()) jobIds.addAll(taskAttemptRepository.findJobIds(request.activeAttemptIds()));
        for (Long jobId : jobIds) {
            jobRepository.findByIdForUpdate(jobId).ifPresent(job -> jobs.put(jobId, job));
        }
        Worker worker = workerRepository.findByIdForUpdate(workerId)
                .orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND));
        Instant now = clock.instant();
        List<HeartbeatResponse.RenewedLease> renewed = new ArrayList<>();
        List<Long> rejected = new ArrayList<>();
        List<Long> cancelled = new ArrayList<>();
        for (Long attemptId : request.activeAttemptIds()) {
            TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElse(null);
            Task task = attempt == null ? null : taskRepository.findById(attempt.getTaskId()).orElse(null);
            boolean owned = attempt != null && task != null && attempt.getWorkerId().equals(workerId)
                    && attemptId.equals(task.getCurrentAttemptId()) && task.getStatus() == TaskStatus.RUNNING && attempt.isActive();
            if (owned && attempt.getLeaseExpiresAt().isAfter(now)) {
                Instant expiresAt = now.plus(workerProperties.leaseDuration());
                if (expiresAt.isBefore(attempt.getLeaseExpiresAt())) { expiresAt = attempt.getLeaseExpiresAt(); }
                attempt.renewLease(expiresAt);
                renewed.add(new HeartbeatResponse.RenewedLease(attemptId, expiresAt));
            } else {
                rejected.add(attemptId);
            }
            Job job = task == null ? null : jobs.get(task.getJobId());
            if (owned && job != null && job.getStatus() == JobStatus.CANCELLING) { cancelled.add(attemptId); }
        }
        // 실행 종료와 보고 거부가 Heartbeat 사이에 발생해도 서버에 남은 취소 대상을 전달한다.
        List<TaskAttempt> currentAttempts = taskAttemptRepository.findCurrentActiveByWorkerId(workerId);
        for (TaskAttempt attempt : currentAttempts) {
            Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow();
            Job job = jobs.get(task.getJobId());
            if (job != null && job.getStatus() == JobStatus.CANCELLING
                    && attempt.getWorkerId().equals(workerId) && attempt.getId().equals(task.getCurrentAttemptId())
                    && task.getStatus() == TaskStatus.RUNNING && attempt.isActive() && !cancelled.contains(attempt.getId())) {
                cancelled.add(attempt.getId());
            }
        }
        boolean hasCurrentAttempt = !currentAttempts.isEmpty() || !request.activeAttemptIds().isEmpty();
        worker.recordHeartbeat(request.availableSlots(), request.cpuUsagePercent(), request.memoryAvailableBytes(), hasCurrentAttempt, now);
        return new HeartbeatResponse(renewed, rejected, cancelled);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<WorkerResponse> getWorkers() {
        return workerRepository.findAll(Sort.by(Sort.Direction.DESC, "id")).stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public WorkerResponse getWorker(long workerId) {
        return toResponse(workerRepository.findById(workerId)
                .orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND)));
    }

    private WorkerResponse toResponse(Worker worker) {
        List<WorkerResponse.ActiveTask> activeTasks = taskAttemptRepository.findCurrentActiveByWorkerId(worker.getId()).stream()
                .map(attempt -> {
                    Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow();
                    return new WorkerResponse.ActiveTask(task.getJobId(), task.getId(), attempt.getId(), task.getFrameNumber(), attempt.getLeaseExpiresAt());
                }).toList();
        boolean busy = !activeTasks.isEmpty();
        return new WorkerResponse(worker.getId(), worker.getName(), worker.getStatus() == WorkerStatus.OFFLINE ? WorkerStatus.OFFLINE : busy ? WorkerStatus.BUSY : worker.getStatus(),
                worker.getCpuCores(), worker.getMemoryBytes(), busy ? Integer.valueOf(0) : worker.getAvailableSlots(), worker.getCpuUsagePercent(),
                worker.getMemoryAvailableBytes(), worker.getLastHeartbeatAt(), worker.getCreatedAt(), activeTasks);
    }
}
