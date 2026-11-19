package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.config.WorkerProperties;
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
    private static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");
    JobRepository jobRepository = mock(JobRepository.class);
    TaskRepository taskRepository = mock(TaskRepository.class);
    TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
    WorkerRepository workerRepository = mock(WorkerRepository.class);
    JobService jobService = mock(JobService.class);
    TaskSelectionService taskSelectionService = mock(TaskSelectionService.class);
    TaskAssignmentService taskAssignmentService = new TaskAssignmentService(jobRepository, taskRepository, taskAttemptRepository,
            workerRepository, jobService, new WorkerProperties("test-token", Duration.ofSeconds(60)), Clock.fixed(NOW, ZoneOffset.UTC), taskSelectionService, new SchedulingProperties(Mode.PULL, Duration.ofSeconds(1), 64), mock(TaskReceiveService.class));

    @Test void noReadyReceiverSkipsTaskSelectionAndEveryRepository() {
        TaskReceiveService receiver = mock(TaskReceiveService.class);
        var central = new TaskAssignmentService(jobRepository, taskRepository, taskAttemptRepository, workerRepository,
                jobService, new WorkerProperties("test-token", Duration.ofSeconds(60)), Clock.fixed(NOW, ZoneOffset.UTC),
                taskSelectionService, new SchedulingProperties(Mode.CENTRAL_LONG_POLL, Duration.ofSeconds(1), 64), receiver);
        assertTrue(central.assignNext().isEmpty());
        verifyNoInteractions(taskSelectionService, jobRepository, taskRepository, taskAttemptRepository, workerRepository, jobService);
    }

    @Test void missingTaskStillChecksWorkerAfterSelection() {
        when(taskSelectionService.selectForAssignment()).thenReturn(Optional.empty());
        when(workerRepository.findByIdForUpdate(1L)).thenReturn(Optional.empty());

        var failure = assertThrows(BusinessException.class, () -> taskAssignmentService.claim(1));

        assertEquals("WORKER_NOT_FOUND", failure.getErrorCode().getCode());
        var order = inOrder(taskSelectionService, workerRepository);
        order.verify(taskSelectionService).selectForAssignment();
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
