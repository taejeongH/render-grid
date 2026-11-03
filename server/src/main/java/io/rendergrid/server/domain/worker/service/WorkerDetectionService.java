package io.rendergrid.server.domain.worker.service;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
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
    private final TransactionTemplate transactionTemplate;
    // 순회 위치는 최적화용이다. 재기동 시 0부터 다시 검사해도 DB 상태로 판정한다.
    private long afterWorkerId;
    private long afterAttemptId;

    public WorkerDetectionService(WorkerRepository workerRepository, TaskAttemptRepository taskAttemptRepository,
                                  TaskRepository taskRepository, JobRepository jobRepository,
                                  WorkerProperties workerProperties, Clock clock,
                                  PlatformTransactionManager transactionManager) {
        this.workerRepository = workerRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.taskRepository = taskRepository;
        this.jobRepository = jobRepository;
        this.workerProperties = workerProperties;
        this.clock = clock;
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
     * 반환값과 로그는 만료 후보 관측이며 소유권 회수·EXPIRED 전이·재시도 예약은 아직 수행하지 않는다.
     */
    public boolean detectAttempt(long attemptId) {
        return Boolean.TRUE.equals(transactionTemplate.execute(transaction -> {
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
            // 여기서는 후보만 기록한다. 소유권 회수와 재시도 전이는 후속 복구 기능의 책임이다.
            log.atInfo().addKeyValue("event", "attempt_detection").addKeyValue("observed_at", now)
                    .addKeyValue("result", detected ? "expired_candidate" : "skipped")
                    .addKeyValue("job_id", job == null ? null : job.getId())
                    .addKeyValue("task_id", task == null ? null : task.getId())
                    .addKeyValue("attempt_id", attemptId)
                    .addKeyValue("worker_id", attempt == null ? null : attempt.getWorkerId())
                    .addKeyValue("lease_expires_at", attempt == null ? null : attempt.getLeaseExpiresAt())
                    .log("Attempt 만료 검사");
            return detected;
        }));
    }
}
