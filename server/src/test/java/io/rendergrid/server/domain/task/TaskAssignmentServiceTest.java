package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.config.TestPerformanceEvents;
import org.springframework.test.util.ReflectionTestUtils;
import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.SchedulingProperties.Mode;
import io.rendergrid.server.domain.task.service.TaskReceiveService;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskSelectionService;
import io.rendergrid.server.domain.worker.entity.Worker;
import io.rendergrid.server.domain.worker.entity.WorkerStatus;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskAssignmentServiceTest {
    @Test void budgetMismatchAfterCandidateSelectionDoesNotCreateAttemptOrOccupySlot() {
        Job job = new Job(1L, "scene.blend", "Scene", 1, 1, JobStatus.PENDING, NOW, null, null);
        Task task = new Task(10L, 1, TaskStatus.PENDING, 1, 0, null, NOW, NOW);
        task.requireLargerRenderBudget(1024);
        when(taskSelectionService.selectForAssignment(List.of(1L)))
                .thenReturn(Optional.of(new TaskSelectionService.SelectedTask(job, task)));
        Worker worker = new Worker("small", WorkerStatus.IDLE, 4, 4096L, NOW, NOW);
        worker.configureRenderMemory(1024L);
        when(workerRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(worker));
        assertTrue(taskAssignmentService.claim(1L).isEmpty());
        assertNull(worker.getAvailableSlots());
        verifyNoInteractions(taskAttemptRepository, jobService);
    }

    private static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");
    JobRepository jobRepository = mock(JobRepository.class);
    TaskRepository taskRepository = mock(TaskRepository.class);
    TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
    WorkerRepository workerRepository = mock(WorkerRepository.class);
    JobService jobService = mock(JobService.class);
    TaskSelectionService taskSelectionService = mock(TaskSelectionService.class);
    TaskAssignmentService taskAssignmentService = new TaskAssignmentService(jobRepository, taskRepository, taskAttemptRepository,
            workerRepository, jobService, new WorkerProperties("test-token", Duration.ofSeconds(60)), Clock.fixed(NOW, ZoneOffset.UTC), taskSelectionService, new SchedulingProperties(Mode.PULL, Duration.ofSeconds(1), 64), mock(TaskReceiveService.class));

    @Test void disabledInstrumentationDoesNotBuildDiagnosticCandidateList() {
        assertFalse(TestPerformanceEvents.enabled());
        TaskReceiveService receiver = mock(TaskReceiveService.class);
        var central = new TaskAssignmentService(jobRepository, taskRepository, taskAttemptRepository, workerRepository,
                jobService, new WorkerProperties("test-token", Duration.ofSeconds(60)), Clock.fixed(NOW, ZoneOffset.UTC),
                taskSelectionService, new SchedulingProperties(Mode.CENTRAL_LONG_POLL, Duration.ofSeconds(1), 64), receiver);
        UUID requestId = UUID.randomUUID();
        when(receiver.readyRequests()).thenReturn(Map.of(1L, requestId, 2L, UUID.randomUUID()));
        when(receiver.isReady(1L, requestId)).thenReturn(true);
        Job job = new Job(1L, "scene.blend", "Scene", 1, 1, JobStatus.PENDING, NOW, null, null);
        Task task = new Task(10L, 1, TaskStatus.PENDING, 1, 0, null, NOW, NOW);
        ReflectionTestUtils.setField(job, "id", 10L);
        ReflectionTestUtils.setField(task, "id", 20L);
        when(taskSelectionService.selectForAssignment(anyCollection())).thenReturn(Optional.of(new TaskSelectionService.SelectedTask(job, task)));
        Worker worker = mock(Worker.class);
        when(worker.canClaim(NOW, Duration.ofSeconds(60))).thenReturn(true);
        when(worker.supportsRenderBudget(null)).thenReturn(true);
        when(worker.getIdleSince()).thenReturn(NOW);
        when(workerRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(worker));
        var first = mock(WorkerRepository.ReadyWorker.class);
        var unused = mock(WorkerRepository.ReadyWorker.class);
        when(first.getWorkerId()).thenReturn(1L);
        when(first.getIdleSince()).thenReturn(NOW);
        when(workerRepository.findReadyWorkers(anySet(), any())).thenReturn(List.of(first, unused));
        when(taskAttemptRepository.save(any())).thenAnswer(invocation -> {
            TaskAttempt attempt = invocation.getArgument(0);
            ReflectionTestUtils.setField(attempt, "id", 30L);
            return attempt;
        });
        assertEquals(1L, central.assignNext().orElseThrow().workerId());
        // 선택하지 않은 후보의 식별자는 비활성 계측을 위해서도 읽지 않아야 한다.
        verifyNoInteractions(unused);
    }

    @Test void noReadyReceiverSkipsTaskSelectionAndEveryRepository() {
        TaskReceiveService receiver = mock(TaskReceiveService.class);
        var central = new TaskAssignmentService(jobRepository, taskRepository, taskAttemptRepository, workerRepository,
                jobService, new WorkerProperties("test-token", Duration.ofSeconds(60)), Clock.fixed(NOW, ZoneOffset.UTC),
                taskSelectionService, new SchedulingProperties(Mode.CENTRAL_LONG_POLL, Duration.ofSeconds(1), 64), receiver);
        assertTrue(central.assignNext().isEmpty());
        verifyNoInteractions(taskSelectionService, jobRepository, taskRepository, taskAttemptRepository, workerRepository, jobService);
    }

    @Test void missingTaskStillChecksWorkerAfterSelection() {
        when(taskSelectionService.selectForAssignment(anyCollection())).thenReturn(Optional.empty());
        when(workerRepository.findByIdForUpdate(1L)).thenReturn(Optional.empty());

        var failure = assertThrows(BusinessException.class, () -> taskAssignmentService.claim(1));

        assertEquals("WORKER_NOT_FOUND", failure.getErrorCode().getCode());
        var order = inOrder(taskSelectionService, workerRepository);
        order.verify(taskSelectionService).selectForAssignment(List.of(1L));
        order.verify(workerRepository).findByIdForUpdate(1L);
        verifyNoInteractions(taskAttemptRepository, jobService);
    }

    @Test void startRejectsExactLeaseBoundaryAndAcceptsOnlyStrictlyFutureLease() {
        Job job = new Job(1L, "scene.blend", "Scene", 1, 1, JobStatus.RUNNING, NOW, NOW, null);
        Worker worker = new Worker("worker", WorkerStatus.BUSY, null, null, NOW, NOW);
        Task task = new Task(10L, 1, TaskStatus.RUNNING, 1, 0, 30L, NOW, NOW);
        when(taskAttemptRepository.findJobIds(List.of(30L))).thenReturn(List.of(10L));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job));
        when(workerRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(worker));
        when(taskRepository.findById(20L)).thenReturn(Optional.of(task));
        for (Instant expiry : List.of(NOW.minusNanos(1), NOW, NOW.plusNanos(1))) {
            TaskAttempt attempt = new TaskAttempt(20L, 1L, 1, 1, AttemptStatus.ASSIGNED, expiry, NOW, null, null, null, null);
            when(taskAttemptRepository.findById(30L)).thenReturn(Optional.of(attempt));
            if (expiry.isAfter(NOW)) {
                taskAssignmentService.start(30, 1);
                assertEquals(AttemptStatus.RUNNING, attempt.getStatus());
                assertEquals(NOW, attempt.getStartedAt());
            } else {
                assertThrows(BusinessException.class, () -> taskAssignmentService.start(30, 1));
                assertEquals(AttemptStatus.ASSIGNED, attempt.getStatus());
                assertNull(attempt.getStartedAt());
            }
            assertEquals(expiry, attempt.getLeaseExpiresAt());
        }
        var order = inOrder(jobRepository, workerRepository, taskAttemptRepository, taskRepository);
        order.verify(taskAttemptRepository).findJobIds(List.of(30L));
        order.verify(jobRepository).findByIdForUpdate(10L);
        order.verify(workerRepository).findByIdForUpdate(1L);
        order.verify(taskAttemptRepository).findById(30L);
        order.verify(taskRepository).findById(20L);
    }
}
