package io.rendergrid.server.domain.worker;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.worker.dto.HeartbeatRequest;
import io.rendergrid.server.domain.worker.entity.Worker;
import io.rendergrid.server.domain.worker.entity.WorkerStatus;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import io.rendergrid.server.domain.worker.service.WorkerService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkerIdleContinuityTest {
    @Test void expiredHeartbeatResetsIdlePeriodEvenBeforeOfflineDetection() {
        Instant initial = Instant.parse("2026-11-19T00:00:00Z");
        for (long elapsed : new long[]{29, 30, 31}) {
            AtomicReference<Instant> now = new AtomicReference<>(initial);
            Clock clock = mock(Clock.class);
            when(clock.instant()).thenAnswer(call -> now.get());
            Worker worker = new Worker("worker", WorkerStatus.IDLE, 2, null, null, initial);
            WorkerRepository workerRepository = mock(WorkerRepository.class);
            when(workerRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(worker));
            var properties = new WorkerProperties("test-token", Duration.ofSeconds(60), Duration.ofSeconds(30), Duration.ofSeconds(5), 200);
            var service = new WorkerService(workerRepository, mock(TaskRepository.class), mock(TaskAttemptRepository.class),
                    mock(JobRepository.class), properties, clock, mock(ApplicationEventPublisher.class));
            var heartbeat = new HeartbeatRequest(1, null, null, List.of());
            service.heartbeat(1, heartbeat);
            assertEquals(initial, worker.getIdleSince());
            now.set(initial.plusSeconds(elapsed));
            assertEquals(WorkerStatus.IDLE, worker.getStatus());
            service.heartbeat(1, heartbeat);
            assertEquals(elapsed < 30 ? initial : now.get(), worker.getIdleSince(), "수신 간격: " + elapsed);
            // 새 기간 안의 정상 반복 보고는 유휴 시작을 다시 바꾸지 않는다.
            Instant idleSince = worker.getIdleSince();
            now.set(now.get().plusSeconds(10));
            service.heartbeat(1, heartbeat);
            assertEquals(idleSince, worker.getIdleSince());
        }
    }
}
