package io.rendergrid.server.domain.task;

import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.AttemptQueryService;
import io.rendergrid.server.domain.task.service.TaskService;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.task.controller.TaskController;
import io.rendergrid.server.domain.task.controller.InternalTaskController;
import io.rendergrid.server.domain.task.service.AttemptExecutionService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.task.entity.*;
import io.rendergrid.server.domain.task.repository.*;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TaskCancellationServiceTest {
    static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");
    JobRepository jobRepository = mock(JobRepository.class);
    TaskRepository taskRepository = mock(TaskRepository.class);
    TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
    JobService jobService = mock(JobService.class);
    TaskCancellationService service = new TaskCancellationService(jobRepository, taskRepository,
            taskAttemptRepository, jobService, Clock.fixed(NOW, ZoneOffset.UTC));
    Job job = new Job(1L, "scene.blend", "Scene", 1, 1, JobStatus.RUNNING, NOW, NOW, null);
    Task task = new Task(10L, 1, TaskStatus.RUNNING, 1, 0, 30L, NOW, NOW);
    TaskAttempt attempt = new TaskAttempt(20L, 1L, 1, 1, AttemptStatus.ASSIGNED,
            NOW.minusSeconds(1), NOW, null, null, null, null);

    @BeforeEach void setup() {
        ReflectionTestUtils.setField(job, "id", 10L);
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job));
        when(taskAttemptRepository.findJobIds(List.of(30L))).thenReturn(List.of(10L));
        when(taskRepository.findById(20L)).thenReturn(Optional.of(task));
        when(taskAttemptRepository.findById(30L)).thenReturn(Optional.of(attempt));
    }

    @Test void cancellationStartsOnlyForPendingAndRunningJobs() {
        for (JobStatus initialStatus : List.of(JobStatus.PENDING, JobStatus.RUNNING)) {
            ReflectionTestUtils.setField(job, "status", initialStatus);
            Task pendingTask = new Task(10L, 2, TaskStatus.PENDING, 1, 0, null, NOW, NOW);
            when(taskRepository.findByJobIdAndStatus(10L, TaskStatus.PENDING)).thenReturn(List.of(pendingTask));

            service.cancel(10L);

            assertEquals(JobStatus.CANCELLING, job.getStatus());
            assertEquals(TaskStatus.CANCELLED, pendingTask.getStatus());
            assertEquals(TaskStatus.RUNNING, task.getStatus());
            assertEquals(AttemptStatus.ASSIGNED, attempt.getStatus());
            assertEquals(NOW, job.getStartedAt());
            assertNull(job.getFinishedAt());
        }
        verify(jobRepository, times(2)).findByIdForUpdate(10L);
        verify(taskRepository, times(2)).findByJobIdAndStatus(10L, TaskStatus.PENDING);
        verify(jobService, times(2)).aggregateJobStatus(10L);
        verifyNoInteractions(taskAttemptRepository);
    }

    @Test void repeatedCancellationDoesNotRevisitTasksOrAggregateJob() {
        for (JobStatus initialStatus : List.of(JobStatus.CANCELLING, JobStatus.CANCELLED)) {
            ReflectionTestUtils.setField(job, "status", initialStatus);
            ReflectionTestUtils.setField(job, "finishedAt", initialStatus == JobStatus.CANCELLED ? NOW.minusSeconds(1) : null);
            Instant originalFinishedAt = job.getFinishedAt();

            service.cancel(10L);
            service.cancel(10L);

            assertEquals(initialStatus, job.getStatus());
            assertEquals(NOW, job.getStartedAt());
            assertEquals(originalFinishedAt, job.getFinishedAt());
            assertEquals(TaskStatus.RUNNING, task.getStatus());
            assertEquals(AttemptStatus.ASSIGNED, attempt.getStatus());
        }
        verify(jobRepository, times(4)).findByIdForUpdate(10L);
        verifyNoInteractions(taskRepository, taskAttemptRepository, jobService);
    }

    @Test void terminalJobsRejectCancellationWithoutChangingStateOrTimestamps() {
        for (JobStatus initialStatus : List.of(JobStatus.COMPLETED, JobStatus.PARTIALLY_COMPLETED, JobStatus.FAILED)) {
            ReflectionTestUtils.setField(job, "status", initialStatus);
            ReflectionTestUtils.setField(job, "finishedAt", NOW.minusSeconds(1));

            BusinessException exception = assertThrows(BusinessException.class, () -> service.cancel(10L));

            assertEquals(JobErrorCode.JOB_CANCEL_NOT_ALLOWED, exception.getErrorCode());
            assertEquals(initialStatus, job.getStatus());
            assertEquals(NOW, job.getStartedAt());
            assertEquals(NOW.minusSeconds(1), job.getFinishedAt());
            assertEquals(TaskStatus.RUNNING, task.getStatus());
            assertEquals(AttemptStatus.ASSIGNED, attempt.getStatus());
        }
        verifyNoInteractions(taskRepository, taskAttemptRepository, jobService);
    }

    @Test void expiredCancellationIsIdempotentAndDoesNotRestoreLeaseOrChangeDiagnostics() {
        attempt.recordExecution(10, 1, "EXECUTION_INTERRUPTED", "중단", NOW);
        service.cancel(10);
        assertEquals("CANCELLED", service.confirm(30, 1));
        assertEquals("CANCELLED", service.confirm(30, 1));
        assertEquals(TaskStatus.CANCELLED, task.getStatus());
        assertEquals(AttemptStatus.CANCELLED, attempt.getStatus());
        assertEquals(NOW, attempt.getFinishedAt());
        assertEquals(NOW.minusSeconds(1), attempt.getLeaseExpiresAt());
        assertEquals("EXECUTION_INTERRUPTED", attempt.getFailureReason());
        verify(jobService, times(2)).aggregateJobStatus(10L);
    }

    @Test void rejectsWrongWorkerReplacedAttemptAndNonCancellationWithoutChangingState() {
        assertThrows(BusinessException.class, () -> service.confirm(30, 1));
        service.cancel(10);
        assertThrows(BusinessException.class, () -> service.confirm(30, 2));
        ReflectionTestUtils.setField(task, "currentAttemptId", 31L);
        assertThrows(BusinessException.class, () -> service.confirm(30, 1));
        assertEquals(TaskStatus.RUNNING, task.getStatus());
        assertEquals(AttemptStatus.ASSIGNED, attempt.getStatus());
    }

    @Test void supersededConfirmationReturnsExplicitFinalDispositionWithoutChangingTaskOrLease() throws Exception {
        attempt.requestSupersededStop(NOW);
        ReflectionTestUtils.setField(task, "status", TaskStatus.COMPLETED);
        ReflectionTestUtils.setField(job, "status", JobStatus.COMPLETED);
        var mvc = MockMvcBuilders.standaloneSetup(new InternalTaskController(mock(TaskAssignmentService.class),
                mock(AttemptExecutionService.class), mock(TaskFailureService.class), service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post("/api/v1/internal/attempts/30/cancelled").header("X-Worker-Id", "1"))
                .andExpect(status().isNoContent()).andExpect(header().string("X-Result-Disposition", "ALREADY_COMPLETED"));
        assertEquals(TaskStatus.COMPLETED, task.getStatus());
        assertEquals(AttemptStatus.EXPIRED, attempt.getStatus());
        assertEquals(NOW.minusSeconds(1), attempt.getLeaseExpiresAt());
        assertEquals(NOW, attempt.getStopConfirmedAt());
    }

    @Test void validatesHttpAndTerminalJobsWhileCancellationRepeatsAreAccepted() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new TaskController(mock(TaskService.class), mock(AttemptQueryService.class), mock(TaskFailureService.class), service),
                new InternalTaskController(mock(TaskAssignmentService.class), mock(AttemptExecutionService.class), mock(TaskFailureService.class), service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post("/api/v1/jobs/0/cancel")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/jobs/11/cancel")).andExpect(status().isNotFound());
        for (String workerId : List.of("0", "-1", "1.0", "9223372036854775808")) {
            mvc.perform(post("/api/v1/internal/attempts/30/cancelled").header("X-Worker-Id", workerId))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/v1/internal/attempts/30/cancelled")).andExpect(status().isBadRequest());
        for (JobStatus status : List.of(JobStatus.COMPLETED, JobStatus.PARTIALLY_COMPLETED, JobStatus.FAILED)) {
            ReflectionTestUtils.setField(job, "status", status);
            mvc.perform(post("/api/v1/jobs/10/cancel")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("JOB_CANCEL_NOT_ALLOWED"));
        }
        ReflectionTestUtils.setField(job, "status", JobStatus.RUNNING);
        mvc.perform(post("/api/v1/jobs/10/cancel")).andExpect(status().isAccepted());
        mvc.perform(post("/api/v1/jobs/10/cancel")).andExpect(status().isAccepted());
        mvc.perform(post("/api/v1/internal/attempts/30/cancelled").header("X-Worker-Id", "1"))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/internal/attempts/30/cancelled").header("X-Worker-Id", "1"))
                .andExpect(status().isNoContent());
        ReflectionTestUtils.setField(job, "status", JobStatus.CANCELLED);
        mvc.perform(post("/api/v1/jobs/10/cancel")).andExpect(status().isAccepted());
    }
}
