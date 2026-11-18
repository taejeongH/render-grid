package io.rendergrid.server.domain.task;

import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.service.TaskSelectionService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskSelectionServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");
    private final JobRepository jobRepository = mock(JobRepository.class);
    private final TaskRepository taskRepository = mock(TaskRepository.class);
    private final TaskSelectionService taskSelectionService = new TaskSelectionService(jobRepository, taskRepository,
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test void selectsFirstReadyFrameAndDoesNotInspectLaterJobs() {
        Job job = job(JobStatus.PENDING);
        Task task = new Task(10L, 3, TaskStatus.PENDING, 1, 0, null, NOW, NOW);
        when(jobRepository.findClaimableJobIds()).thenReturn(List.of(10L, 20L));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job));
        when(taskRepository.findReadyTasks(10L, TaskStatus.PENDING, NOW, PageRequest.of(0, 1))).thenReturn(List.of(task));

        var selected = taskSelectionService.selectForAssignment().orElseThrow();

        assertSame(job, selected.job());
        assertSame(task, selected.task());
        var order = inOrder(jobRepository, taskRepository);
        order.verify(jobRepository).findClaimableJobIds();
        order.verify(jobRepository).findByIdForUpdate(10L);
        order.verify(taskRepository).findReadyTasks(10L, TaskStatus.PENDING, NOW, PageRequest.of(0, 1));
        verify(jobRepository, never()).findByIdForUpdate(20L);
    }

    @Test void skipsDeletedCancelledAndNotYetReadyJobsUnderTheirLocks() {
        Job running = job(JobStatus.RUNNING);
        Task task = new Task(40L, 1, TaskStatus.PENDING, 1, 0, null, NOW, NOW);
        when(jobRepository.findClaimableJobIds()).thenReturn(List.of(10L, 20L, 30L, 40L));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.empty());
        when(jobRepository.findByIdForUpdate(20L)).thenReturn(Optional.of(job(JobStatus.CANCELLING)));
        when(jobRepository.findByIdForUpdate(30L)).thenReturn(Optional.of(job(JobStatus.PENDING)));
        when(jobRepository.findByIdForUpdate(40L)).thenReturn(Optional.of(running));
        when(taskRepository.findReadyTasks(40L, TaskStatus.PENDING, NOW, PageRequest.of(0, 1))).thenReturn(List.of(task));

        assertSame(task, taskSelectionService.selectForAssignment().orElseThrow().task());

        var order = inOrder(jobRepository, taskRepository);
        order.verify(jobRepository).findByIdForUpdate(10L);
        order.verify(jobRepository).findByIdForUpdate(20L);
        order.verify(jobRepository).findByIdForUpdate(30L);
        order.verify(taskRepository).findReadyTasks(30L, TaskStatus.PENDING, NOW, PageRequest.of(0, 1));
        order.verify(jobRepository).findByIdForUpdate(40L);
        order.verify(taskRepository).findReadyTasks(40L, TaskStatus.PENDING, NOW, PageRequest.of(0, 1));
        verify(taskRepository, never()).findReadyTasks(eq(20L), any(), any(), any());
    }

    @Test void emptyQueueDoesNotAcquireJobLocks() {
        assertTrue(taskSelectionService.selectForAssignment().isEmpty());
        verify(jobRepository).findClaimableJobIds();
        verifyNoMoreInteractions(jobRepository);
        verifyNoInteractions(taskRepository);
    }

    private Job job(JobStatus status) {
        return new Job(1L, "scene.blend", "Scene", 1, 3, status, NOW, null, null);
    }
}
