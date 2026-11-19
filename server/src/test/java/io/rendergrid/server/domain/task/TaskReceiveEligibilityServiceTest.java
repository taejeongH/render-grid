package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.service.TaskReceiveEligibilityService;
import io.rendergrid.server.domain.worker.entity.Worker;
import io.rendergrid.server.domain.worker.entity.WorkerStatus;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskReceiveEligibilityServiceTest {
    final Instant now = Instant.parse("2026-11-18T00:00:00Z");
    final WorkerRepository workerRepository = mock(WorkerRepository.class);
    final TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
    final TaskReceiveEligibilityService service = new TaskReceiveEligibilityService(workerRepository, taskAttemptRepository,
            new WorkerProperties("test-token", Duration.ofSeconds(60)), Clock.fixed(now, ZoneOffset.UTC));

    @Test void rejectsMissingUnreportedStaleAndOccupiedWorkers() {
        assertThrows(BusinessException.class, () -> service.requireReady(1));
        for (int scenario = 0; scenario < 4; scenario++) {
            Worker worker = new Worker("worker", WorkerStatus.IDLE, 1, null, null, now);
            if (scenario != 0) worker.recordHeartbeat(scenario == 3 ? 0 : 1, null, null, false,
                    scenario == 2 ? now.minusSeconds(60) : now, Duration.ofSeconds(60));
            when(workerRepository.findById(1L)).thenReturn(Optional.of(worker));
            if (scenario == 1) assertDoesNotThrow(() -> service.requireReady(1));
            else assertThrows(BusinessException.class, () -> service.requireReady(1));
        }
    }

    @Test void activeOrUnconfirmedAttemptBlocksReportedIdleSlot() {
        Worker worker = new Worker("worker", WorkerStatus.IDLE, 1, null, null, now);
        worker.recordHeartbeat(1, null, null, false, now, Duration.ofSeconds(60));
        when(workerRepository.findById(1L)).thenReturn(Optional.of(worker));
        when(taskAttemptRepository.findCurrentActiveByWorkerId(1L)).thenReturn(List.of(mock(TaskAttempt.class)));
        assertThrows(BusinessException.class, () -> service.requireReady(1));
        when(taskAttemptRepository.findCurrentActiveByWorkerId(1L)).thenReturn(List.of());
        when(taskAttemptRepository.findPendingStopsByWorkerId(1L)).thenReturn(List.of(mock(TaskAttempt.class)));
        assertThrows(BusinessException.class, () -> service.requireReady(1));
    }
}
