package io.rendergrid.server.domain.worker.service;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.dto.MemoryUsage;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.service.TaskRetryPolicy;
import io.rendergrid.server.domain.worker.entity.Worker;
import io.rendergrid.server.domain.worker.entity.WorkerStatus;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class WorkerDetectionService {
    private static final Logger log = LoggerFactory.getLogger(WorkerDetectionService.class);
    private final WorkerRepository workerRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final TaskRepository taskRepository;
    private final JobRepository jobRepository;
    private final WorkerProperties workerProperties;
    private final Clock clock;
    private final JobService jobService;
    private final TransactionTemplate transactionTemplate;
    // 순회 위치는 최적화용이다. 재기동 시 0부터 다시 검사해도 DB 상태로 판정한다.
    private long afterWorkerId;
    private long afterAttemptId;

    public WorkerDetectionService(WorkerRepository workerRepository, TaskAttemptRepository taskAttemptRepository,
                                  TaskRepository taskRepository, JobRepository jobRepository,
                                  WorkerProperties workerProperties, Clock clock,
                                  PlatformTransactionManager transactionManager, JobService jobService) {
        this.workerRepository = workerRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.taskRepository = taskRepository;
        this.jobRepository = jobRepository;
        this.workerProperties = workerProperties;
        this.clock = clock;
        this.jobService = jobService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * ID 기반 제한 조회로 무응답 Worker와 만료 Attempt 후보를 나누어 검사한다.
     * 순회 위치 변경은 동기화하고 대상별 처리는 독립 트랜잭션으로 격리한다.
     * 일부 대상의 실패는 로그에 남기고 순회를 계속하며 다음 순환에서 다시 평가한다.
     */
    public synchronized void scan() {
        Instant observedAt = clock.instant();
        var page = PageRequest.of(0, workerProperties.detectionBatchSize());
        List<Long> workerIds = workerRepository.findUnresponsiveIds(afterWorkerId,
                observedAt.minus(workerProperties.offlineThreshold()), page);
        for (long workerId : workerIds) {
            try {
                detectWorker(workerId);
            } catch (RuntimeException failure) {
                log.atError().addKeyValue("event", "worker_detection").addKeyValue("result", "error")
                        .addKeyValue("observed_at", clock.instant()).addKeyValue("worker_id", workerId)
                        .setCause(failure).log("Worker 장애 검사 실패");
            }
        }
        afterWorkerId = workerIds.size() < page.getPageSize() ? 0 : workerIds.getLast();
        List<Long> attemptIds = taskAttemptRepository.findExpiredCurrentIds(afterAttemptId, observedAt, page);
        for (long attemptId : attemptIds) {
            try {
                detectAttempt(attemptId);
            } catch (RuntimeException failure) {
                log.atError().addKeyValue("event", "attempt_detection").addKeyValue("result", "error")
                        .addKeyValue("observed_at", clock.instant()).addKeyValue("attempt_id", attemptId)
                        .setCause(failure).log("Attempt 만료 검사 실패");
            }
        }
        afterAttemptId = attemptIds.size() < page.getPageSize() ? 0 : attemptIds.getLast();
    }

    /**
     * Worker 잠금을 얻은 뒤 최신 Heartbeat를 다시 확인하여 무응답인 경우에만 OFFLINE으로 전환한다.
     * 신규 트랜잭션에서 확정하며 활성 Attempt의 Lease와 상태는 변경하지 않는다.
     */
    public void detectWorker(long workerId) {
        WorkerObservation observation = transactionTemplate.execute(transaction -> {
            Worker worker = workerRepository.findByIdForUpdate(workerId).orElse(null);
            Instant now = clock.instant();
            boolean detected = worker != null && worker.getStatus() != WorkerStatus.OFFLINE
                    && worker.isUnresponsive(now, workerProperties.offlineThreshold());
            if (detected) worker.markOffline();
            return new WorkerObservation(detected, now, worker == null ? null : worker.getLastHeartbeatAt());
        });
        log.atInfo().addKeyValue("event", "worker_detection").addKeyValue("observed_at", observation.observedAt())
                .addKeyValue("worker_id", workerId).addKeyValue("result", observation.detected() ? "offline" : "skipped")
                .addKeyValue("last_heartbeat_at", observation.lastHeartbeatAt()).log("Worker 장애 검사");
    }

    private record WorkerObservation(boolean detected, Instant observedAt, Instant lastHeartbeatAt) {}

    /**
     * 소속 Job을 잠근 뒤 현재 활성 Attempt의 만료 여부를 서버 시각으로 재판정한다.
     * 만료 전이와 재시도 예약 및 Job 집계를 함께 확정한다. 현재 참조와 Worker 슬롯은 유지한다.
     * 취소 중이면 예산 소비 없이 취소하고 일반 복구는 렌더 실패와 같은 예산을 사용한다.
     */
    public boolean detectAttempt(long attemptId) {
        AttemptObservation observation = transactionTemplate.execute(transaction -> {
            List<Long> jobIds = taskAttemptRepository.findJobIds(List.of(attemptId));
            Job job = jobIds.isEmpty() ? null : jobRepository.findByIdForUpdate(jobIds.getFirst()).orElse(null);
            TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElse(null);
            Task task = attempt == null ? null : taskRepository.findById(attempt.getTaskId()).orElse(null);
            Instant now = clock.instant();
            boolean detected = job != null && (job.getStatus() == JobStatus.PENDING
                    || job.getStatus() == JobStatus.RUNNING || job.getStatus() == JobStatus.CANCELLING)
                    && task != null && task.getStatus() == TaskStatus.RUNNING
                    && Long.valueOf(attemptId).equals(task.getCurrentAttemptId()) && attempt.isActive()
                    && !attempt.getLeaseExpiresAt().isAfter(now);
            if (detected) {
                attempt.expire(now);
                if (job.getStatus() == JobStatus.CANCELLING) {
                    task.cancel(now);
                } else {
                    boolean retryable = true;
                    MemoryUsage usage = MemoryUsage.from(attempt);
                    // 관측 보고만 도착하고 실패 요청이 유실됐어도 확인된 OOM 상한을 잊지 않는다.
                    if ("MEMORY_LIMIT_EXCEEDED".equals(attempt.getFailureReason()) && usage != null && usage.limitExceeded()
                            && workerRepository.findById(attempt.getWorkerId())
                            .map(worker -> Long.valueOf(usage.limitBytes()).equals(worker.getRenderMemoryLimitBytes())).orElse(false)) {
                        task.requireLargerRenderBudget(usage.limitBytes());
                        retryable = workerRepository.existsLargerRenderWorker(task.getMinimumRenderBudgetBytes(),
                                now.minus(workerProperties.offlineThreshold()));
                    }
                    task.fail(retryable, now, TaskRetryPolicy.availableAt(task.getRetryCount(), now));
                }
                jobService.aggregateJobStatus(job.getId());
            }
            return new AttemptObservation(detected, now, job == null ? null : job.getId(),
                    task == null ? null : task.getId(), attempt == null ? null : attempt.getWorkerId(),
                    attempt == null ? null : attempt.getLeaseExpiresAt());
        });
        // 커밋 후 기록하여 롤백된 전이가 복구 성공으로 집계되지 않게 한다.
        log.atInfo().addKeyValue("event", "attempt_detection").addKeyValue("observed_at", observation.observedAt())
                .addKeyValue("result", observation.recovered() ? "recovered" : "skipped")
                .addKeyValue("job_id", observation.jobId()).addKeyValue("task_id", observation.taskId())
                .addKeyValue("attempt_id", attemptId).addKeyValue("worker_id", observation.workerId())
                .addKeyValue("lease_expires_at", observation.leaseExpiresAt()).log("Attempt 만료 복구 검사");
        return observation.recovered();
    }

    private record AttemptObservation(boolean recovered, Instant observedAt, Long jobId, Long taskId,
                                      Long workerId, Instant leaseExpiresAt) {}
}
