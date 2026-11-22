package io.rendergrid.server.domain.worker;

import org.springframework.context.ApplicationEventPublisher;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.*;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.entity.*;
import io.rendergrid.server.domain.task.repository.*;
import io.rendergrid.server.domain.worker.dto.*;
import io.rendergrid.server.domain.worker.entity.*;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import io.rendergrid.server.domain.worker.service.WorkerService;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class WorkerServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");
    WorkerRepository workerRepository = mock(WorkerRepository.class);
    TaskRepository taskRepository = mock(TaskRepository.class);
    TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
    JobRepository jobRepository = mock(JobRepository.class);
    WorkerService workerService = new WorkerService(workerRepository, taskRepository, taskAttemptRepository,
            jobRepository, new WorkerProperties("test-token", Duration.ofSeconds(60)), Clock.fixed(NOW, ZoneOffset.UTC), mock(ApplicationEventPublisher.class));
    Worker worker;
    Task task;
    TaskAttempt attempt;
    Job job;

    @BeforeEach
    void setup() {
        worker = new Worker("one", WorkerStatus.IDLE, 4, 1000L, null, NOW);
        ReflectionTestUtils.setField(worker, "id", 1L);
        job = new Job(1L, "main.blend", "Scene", 1, 1, JobStatus.RUNNING, NOW, NOW, null);
        task = new Task(10L, 1, TaskStatus.RUNNING, 1, 0, 100L, NOW, NOW);
        ReflectionTestUtils.setField(task, "id", 20L);
        attempt = new TaskAttempt(20L, 1L, 1, 1, AttemptStatus.RUNNING, NOW.plusSeconds(5), NOW, NOW, null, null, null);
        ReflectionTestUtils.setField(attempt, "id", 100L);
        when(workerRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(worker));
        when(taskAttemptRepository.findCurrentActiveJobIdsByWorkerId(1L)).thenReturn(List.of(10L));
        when(taskAttemptRepository.findJobIds(List.of(100L))).thenReturn(List.of(10L));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job));
        when(taskAttemptRepository.findById(100L)).thenReturn(Optional.of(attempt));
        when(taskRepository.findById(20L)).thenReturn(Optional.of(task));
        when(taskAttemptRepository.findCurrentActiveByWorkerId(1L)).thenReturn(List.of(attempt));
    }

    private HeartbeatResponse heartbeat() { return workerService.heartbeat(1, new HeartbeatRequest(0, 50.0, 400L, List.of(100L))); }

    @Test void completedTaskStillRepeatsStopCommandAndBlocksIdleSlotUntilExplicitConfirmation() {
        attempt.requestSupersededStop(NOW);
        ReflectionTestUtils.setField(task, "status", TaskStatus.COMPLETED);
        when(taskAttemptRepository.findCurrentActiveByWorkerId(1L)).thenReturn(List.of());
        when(taskAttemptRepository.findPendingStopsByWorkerId(1L)).thenReturn(List.of(attempt));
        for (int count = 0; count < 2; count++) {
            var response = workerService.heartbeat(1, new HeartbeatRequest(1, null, null, List.of()));
            assertEquals(List.of(100L), response.cancelAttemptIds());
            assertEquals(0, worker.getAvailableSlots());
            assertTrue(response.renewedLeases().isEmpty());
        }
        attempt.confirmStop(NOW);
        when(taskAttemptRepository.findPendingStopsByWorkerId(1L)).thenReturn(List.of());
        assertTrue(workerService.heartbeat(1, new HeartbeatRequest(1, null, null, List.of())).cancelAttemptIds().isEmpty());
        assertEquals(1, worker.getAvailableSlots());
    }

    @Test
    void renewsCurrentLeaseAndRecordsResourcesAfterJobAndWorkerLocks() {
        assertEquals(NOW.plusSeconds(60), heartbeat().renewedLeases().getFirst().leaseExpiresAt());
        assertEquals(NOW, worker.getLastHeartbeatAt());
        assertEquals(WorkerStatus.BUSY, worker.getStatus());
        assertEquals(400L, worker.getMemoryAvailableBytes());
        var order = inOrder(jobRepository, workerRepository, taskAttemptRepository);
        order.verify(jobRepository).findByIdForUpdate(10L);
        order.verify(workerRepository).findByIdForUpdate(1L);
        order.verify(taskAttemptRepository).findById(100L);
        assertTrue(heartbeat().rejectedAttemptIds().isEmpty());
    }

    @Test
    void rejectsExpiredBoundaryRevokedForeignAndFinishedAttemptsWithoutChangingLease() {
        for (String scenario : List.of("expired", "boundary", "revoked", "foreign", "finished", "task-finished")) {
            setup();
            switch (scenario) {
                case "expired" -> attempt.renewLease(NOW.minusNanos(1));
                case "boundary" -> attempt.renewLease(NOW);
                case "revoked" -> ReflectionTestUtils.setField(task, "currentAttemptId", 101L);
                case "foreign" -> ReflectionTestUtils.setField(attempt, "workerId", 2L);
                case "finished" -> ReflectionTestUtils.setField(attempt, "status", AttemptStatus.COMPLETED);
                case "task-finished" -> ReflectionTestUtils.setField(task, "status", TaskStatus.COMPLETED);
            }
            Instant original = attempt.getLeaseExpiresAt();
            var response = heartbeat();
            assertTrue(response.renewedLeases().isEmpty(), scenario);
            assertEquals(List.of(100L), response.rejectedAttemptIds(), scenario);
            assertEquals(original, attempt.getLeaseExpiresAt(), scenario);
        }
    }

    @Test
    void sendsCancellationEvenWhenLeaseExpiredAndNeverForForeignOrRevokedAttempt() {
        ReflectionTestUtils.setField(job, "status", JobStatus.CANCELLING);
        assertEquals(List.of(100L), heartbeat().cancelAttemptIds());
        attempt.renewLease(NOW);
        var response = heartbeat();
        assertEquals(List.of(100L), response.rejectedAttemptIds());
        assertEquals(List.of(100L), response.cancelAttemptIds());
        ReflectionTestUtils.setField(task, "currentAttemptId", 101L);
        assertTrue(heartbeat().cancelAttemptIds().isEmpty());
    }

    @Test
    void missingAttemptsAreRejectedAndUnreportedCurrentAttemptStillOccupiesSlot() {
        when(taskAttemptRepository.findById(100L)).thenReturn(Optional.empty());
        assertEquals(List.of(100L), heartbeat().rejectedAttemptIds());
        workerService.heartbeat(1, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(0, worker.getAvailableSlots());
        assertEquals(WorkerStatus.BUSY, worker.getStatus());
        when(taskAttemptRepository.findCurrentActiveByWorkerId(1L)).thenReturn(List.of());
        workerService.heartbeat(1, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(WorkerStatus.IDLE, worker.getStatus());
    }

    @Test
    void returnsNullResourcesBeforeFirstHeartbeat() {
        when(workerRepository.findById(1L)).thenReturn(Optional.of(worker));
        when(taskAttemptRepository.findCurrentActiveByWorkerId(1L)).thenReturn(List.of());
        var response = workerService.getWorker(1);
        assertEquals(WorkerStatus.IDLE, response.status());
        assertNull(response.availableSlots());
        assertNull(response.cpuUsagePercent());
        assertNull(response.memoryAvailableBytes());
        assertNull(response.lastHeartbeatAt());
    }

    @Test
    void rejectsInvalidResourcesAndSlotReportsAndUnknownWorker() {
        assertThrows(BusinessException.class, () -> new HeartbeatRequest(2, null, null, List.of()));
        assertThrows(BusinessException.class, () -> new HeartbeatRequest(1, null, null, List.of(100L)));
        assertThrows(BusinessException.class, () -> new HeartbeatRequest(0, null, null, List.of(100L, 101L)));
        assertThrows(BusinessException.class, () -> new HeartbeatRequest(0, Double.NaN, null, List.of()));
        assertThrows(BusinessException.class, () -> new HeartbeatRequest(0, 101.0, null, List.of()));
        assertThrows(BusinessException.class, () -> new HeartbeatRequest(0, null, -1L, List.of()));
        var failure = assertThrows(BusinessException.class, () -> workerService.heartbeat(2, new HeartbeatRequest(1, null, null, List.of())));
        assertEquals("WORKER_NOT_FOUND", failure.getErrorCode().getCode());
    }
    @Test
    void rejectedOldExecutionKeepsSlotOccupiedAfterCurrentReferenceIsGone() {
        when(taskAttemptRepository.findCurrentActiveByWorkerId(1L)).thenReturn(List.of());
        when(taskAttemptRepository.findById(100L)).thenReturn(Optional.empty());
        assertEquals(List.of(100L), heartbeat().rejectedAttemptIds());
        assertEquals(0, worker.getAvailableSlots());
        worker.markOffline();
        when(workerRepository.findById(1L)).thenReturn(Optional.of(worker));
        assertEquals(WorkerStatus.OFFLINE, workerService.getWorker(1L).status());
        workerService.heartbeat(1L, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(WorkerStatus.IDLE, worker.getStatus());
    }

    @Test
    void validatesDetectionConfigurationAndFreshnessAtBoundary() {
        assertThrows(IllegalArgumentException.class, () -> new WorkerProperties("token", Duration.ofSeconds(60),
                Duration.ZERO, Duration.ofSeconds(5), 100));
        assertThrows(IllegalArgumentException.class, () -> new WorkerProperties("token", Duration.ofSeconds(60),
                Duration.ofSeconds(60), Duration.ZERO, 100));
        assertThrows(IllegalArgumentException.class, () -> new WorkerProperties("token", Duration.ofSeconds(60),
                Duration.ofSeconds(60), Duration.ofSeconds(5), 0));
        assertFalse(worker.canClaim(NOW, Duration.ofSeconds(60)));
        worker.recordHeartbeat(1, null, null, false, NOW.minusSeconds(60), Duration.ofSeconds(60));
        assertTrue(worker.canClaim(NOW.minusNanos(1), Duration.ofSeconds(60)));
        assertFalse(worker.canClaim(NOW, Duration.ofSeconds(60)));
    }
}
