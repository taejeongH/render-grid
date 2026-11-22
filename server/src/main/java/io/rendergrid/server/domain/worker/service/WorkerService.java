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
import io.rendergrid.server.domain.task.service.SchedulingRequested;
import org.springframework.context.ApplicationEventPublisher;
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
    private final ApplicationEventPublisher applicationEventPublisher;

    public WorkerService(WorkerRepository workerRepository, TaskRepository taskRepository,
                         TaskAttemptRepository taskAttemptRepository, JobRepository jobRepository,
                         WorkerProperties workerProperties, Clock clock, ApplicationEventPublisher applicationEventPublisher) {
        this.workerRepository = workerRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.jobRepository = jobRepository;
        this.workerProperties = workerProperties;
        this.clock = clock;
        this.applicationEventPublisher = applicationEventPublisher;
    }

    /**
     * 이름이 같아도 새 Worker ID로 등록하며 이전 실행 권한을 승계하지 않는다.
     * 가용 슬롯은 최초 Heartbeat 전까지 미보고 상태로 둔다.
     */
    @Transactional
    public long register(RegisterWorkerRequest request) {
        Worker worker = new Worker(request.name(), WorkerStatus.IDLE, request.cpuCores(), request.memoryBytes(), null, clock.instant());
        worker.configureRenderMemory(request.renderMemoryLimitBytes());
        return workerRepository.save(worker).getId();
    }

    /**
     * 관련 Job을 ID 순서로 잠근 뒤 Worker를 잠가 생존 정보와 현재 Attempt의 Lease를 처리한다.
     * 유효한 Lease만 연장하고 만료된 실행은 거부하며 취소 대상은 응답으로 전달한다.
     * 서버의 활성 실행 또는 Worker가 보고한 실행이 남으면 슬롯을 0으로 제한한다.
     * 새 Heartbeat는 OFFLINE에서 복귀시킬 수 있지만 만료된 실행 권한은 되살리지 않는다.
     */
    @Transactional
    public HeartbeatResponse heartbeat(long workerId, HeartbeatRequest request) {
        // 식별자만 먼저 조회하고 Job → Worker 순서로 잠근 뒤 변경할 상태를 읽는다.
        Map<Long, Job> jobs = new HashMap<>();
        Set<Long> jobIds = new TreeSet<>(taskAttemptRepository.findCurrentActiveJobIdsByWorkerId(workerId));
        List<TaskAttempt> pendingStops = taskAttemptRepository.findPendingStopsByWorkerId(workerId);
        if (!pendingStops.isEmpty()) jobIds.addAll(taskAttemptRepository.findJobIds(pendingStops.stream().map(TaskAttempt::getId).toList()));
        if (!request.activeAttemptIds().isEmpty()) jobIds.addAll(taskAttemptRepository.findJobIds(request.activeAttemptIds()));
        for (Long jobId : jobIds) {
            jobRepository.findByIdForUpdate(jobId).ifPresent(job -> jobs.put(jobId, job));
        }
        Worker worker = workerRepository.findByIdForUpdate(workerId)
                .orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND));
        Instant now = clock.instant();
        boolean wasReady = worker.canClaim(now, workerProperties.offlineThreshold()) && worker.getIdleSince() != null;
        List<HeartbeatResponse.RenewedLease> renewed = new ArrayList<>();
        List<Long> rejected = new ArrayList<>();
        List<Long> cancelled = new ArrayList<>();
        // Task 완료 후에도 중단 확인이 없는 실행은 매 Heartbeat에서 다시 전달한다.
        for (TaskAttempt attempt : taskAttemptRepository.findPendingStopsByWorkerId(workerId)) cancelled.add(attempt.getId());
        for (Long attemptId : request.activeAttemptIds()) {
            TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElse(null);
            Task task = attempt == null ? null : taskRepository.findById(attempt.getTaskId()).orElse(null);
            boolean owned = attempt != null && task != null && attempt.getWorkerId().equals(workerId)
                    && attemptId.equals(task.getCurrentAttemptId()) && task.getStatus() == TaskStatus.RUNNING && attempt.isActive();
            if (owned && attempt.getLeaseExpiresAt().isAfter(now)) {
                // 정확히 만료 시각에 도달한 Lease는 되살리지 않고 이미 더 긴 Lease도 줄이지 않는다.
                Instant expiresAt = now.plus(workerProperties.leaseDuration());
                if (expiresAt.isBefore(attempt.getLeaseExpiresAt())) { expiresAt = attempt.getLeaseExpiresAt(); }
                attempt.renewLease(expiresAt);
                renewed.add(new HeartbeatResponse.RenewedLease(attemptId, expiresAt));
            } else {
                rejected.add(attemptId);
            }
            Job job = task == null ? null : jobs.get(task.getJobId());
            if (owned && job != null && job.getStatus() == JobStatus.CANCELLING && !cancelled.contains(attemptId)) { cancelled.add(attemptId); }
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
        boolean hasCurrentAttempt = !currentAttempts.isEmpty() || !request.activeAttemptIds().isEmpty()
                || !taskAttemptRepository.findPendingStopsByWorkerId(workerId).isEmpty();
        worker.recordHeartbeat(request.availableSlots(), request.cpuUsagePercent(), request.memoryAvailableBytes(),
                hasCurrentAttempt, now, workerProperties.offlineThreshold());
        if (!wasReady && worker.canClaim(now, workerProperties.offlineThreshold())) {
            applicationEventPublisher.publishEvent(new SchedulingRequested());
        }
        return new HeartbeatResponse(renewed, rejected, cancelled);
    }

    /**
     * 읽기 전용 스냅샷에서 Worker 현황과 현재 활성 실행을 조회하며 장애 상태를 전이하지 않는다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<WorkerResponse> getWorkers() {
        return workerRepository.findAll(Sort.by(Sort.Direction.DESC, "id")).stream().map(this::toResponse).toList();
    }

    /**
     * 지정 Worker의 마지막 생존 정보와 현재 활성 실행을 같은 스냅샷에서 조회한다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public WorkerResponse getWorker(long workerId) {
        return toResponse(workerRepository.findById(workerId)
                .orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND)));
    }

    /**
     * 현재 활성 Attempt가 있으면 슬롯을 0으로 표시하되 OFFLINE 상태를 BUSY로 덮지 않는다.
     * 활성 실행 목록은 상태와 현재 참조를 기준으로 하며 유효 Lease의 보증은 아니다.
     */
    private WorkerResponse toResponse(Worker worker) {
        List<WorkerResponse.ActiveTask> activeTasks = taskAttemptRepository.findCurrentActiveByWorkerId(worker.getId()).stream()
                .map(attempt -> {
                    Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow();
                    return new WorkerResponse.ActiveTask(task.getJobId(), task.getId(), attempt.getId(), task.getFrameNumber(), attempt.getLeaseExpiresAt());
                }).toList();
        boolean busy = !activeTasks.isEmpty();
        return new WorkerResponse(worker.getId(), worker.getName(), worker.getStatus() == WorkerStatus.OFFLINE ? WorkerStatus.OFFLINE : busy ? WorkerStatus.BUSY : worker.getStatus(),
                worker.getCpuCores(), worker.getMemoryBytes(), busy ? Integer.valueOf(0) : worker.getAvailableSlots(), worker.getCpuUsagePercent(),
                worker.getMemoryAvailableBytes(), worker.getLastHeartbeatAt(), worker.getCreatedAt(), activeTasks, worker.getRenderMemoryLimitBytes());
    }
}
