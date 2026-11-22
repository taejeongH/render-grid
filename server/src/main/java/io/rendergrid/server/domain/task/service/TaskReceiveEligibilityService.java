package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.worker.exception.WorkerErrorCode;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.time.Clock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskReceiveEligibilityService {
    private final WorkerRepository workerRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final WorkerProperties workerProperties;
    private final Clock clock;

    public TaskReceiveEligibilityService(WorkerRepository workerRepository, TaskAttemptRepository taskAttemptRepository,
                                         WorkerProperties workerProperties, Clock clock) {
        this.workerRepository = workerRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.workerProperties = workerProperties;
        this.clock = clock;
    }

    /** 대기 등록 전의 준비 상태만 짧게 조회한다. 실제 배정 권한 확정은 이 조회가 대신하지 않는다. */
    @Transactional(readOnly = true)
    public void requireReady(long workerId) {
        var worker = workerRepository.findById(workerId)
                .orElseThrow(() -> new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND));
        if (!worker.canClaim(clock.instant(), workerProperties.offlineThreshold())
                || !taskAttemptRepository.findCurrentActiveByWorkerId(workerId).isEmpty()
                || !taskAttemptRepository.findPendingStopsByWorkerId(workerId).isEmpty()) {
            throw new BusinessException(TaskErrorCode.TASK_RECEIVE_NOT_READY);
        }
    }
}
