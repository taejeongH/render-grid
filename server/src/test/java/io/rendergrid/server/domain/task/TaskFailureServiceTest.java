package io.rendergrid.server.domain.task;

import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.AttemptQueryService;
import io.rendergrid.server.domain.task.service.TaskService;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.task.controller.TaskController;
import io.rendergrid.server.domain.task.controller.InternalTaskController;
import io.rendergrid.server.domain.task.service.AttemptExecutionService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.dto.FailAttemptRequest;
import io.rendergrid.server.domain.task.entity.*;
import io.rendergrid.server.domain.task.repository.*;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import java.time.*;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TaskFailureServiceTest {
    static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");
    JobRepository jobRepository = mock(JobRepository.class);
    TaskRepository taskRepository = mock(TaskRepository.class);
    TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
    JobService jobService = mock(JobService.class);
    ProjectRepository projectRepository = mock(ProjectRepository.class);
    TaskFailureService service = new TaskFailureService(jobRepository, taskRepository, taskAttemptRepository,
            jobService, Clock.fixed(NOW, ZoneOffset.UTC), mock(WorkerRepository.class), new WorkerProperties("test-token", Duration.ofSeconds(60)), projectRepository);
    Task task;
    TaskAttempt attempt;

    @BeforeEach void setup() {
        when(jobRepository.findProjectId(10L)).thenReturn(Optional.of(1L));
        when(projectRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(new Project("fixture", "fixture/archive.zip", NOW)));
        when(taskAttemptRepository.findJobIds(List.of(30L))).thenReturn(List.of(10L));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job(JobStatus.RUNNING)));
        fixture(0, AttemptStatus.ASSIGNED);
    }

    Job job(JobStatus status) {
        Job job = new Job(1L, "scene.blend", "Scene", 1, 1, status, NOW, NOW, null);
        ReflectionTestUtils.setField(job, "id", 10L);
        return job;
    }

    void fixture(int retryCount, AttemptStatus status) {
        task = new Task(10L, 1, TaskStatus.RUNNING, 1, retryCount, 30L, NOW, NOW);
        attempt = new TaskAttempt(20L, 1L, 1, retryCount + 1, status, NOW.plusSeconds(60), NOW, null, null, null, null);
        when(taskRepository.findById(20L)).thenReturn(Optional.of(task));
        when(taskAttemptRepository.findById(30L)).thenReturn(Optional.of(attempt));
    }

    @Test void capsAtFourExecutionsAndSchedulesExponentialJitterWithoutRenewingLease() {
        for (int retryCount = 0; retryCount < 4; retryCount++) {
            fixture(retryCount, AttemptStatus.ASSIGNED);
            var request = new FailAttemptRequest("RENDER_ERROR", "실행 실패");
            service.fail(30, 1, request);
            assertEquals(AttemptStatus.FAILED, attempt.getStatus());
            assertEquals(NOW, attempt.getFinishedAt());
            assertEquals(NOW.plusSeconds(60), attempt.getLeaseExpiresAt());
            if (retryCount < 3) {
                long base = 10L << retryCount;
                assertEquals(TaskStatus.PENDING, task.getStatus());
                assertEquals(retryCount + 1, task.getRetryCount());
                assertFalse(task.getRetryAvailableAt().isBefore(NOW.plusSeconds(base)));
                assertFalse(task.getRetryAvailableAt().isAfter(NOW.plusMillis(base * 1200)));
            } else {
                assertEquals(TaskStatus.FAILED, task.getStatus());
                assertNull(task.getRetryAvailableAt());
            }
            Instant ready = task.getRetryAvailableAt();
            service.fail(30, 1, request);
            assertEquals(ready, task.getRetryAvailableAt());
            assertEquals(Math.min(retryCount + 1, 3), task.getRetryCount());
        }
        verify(jobService, times(4)).aggregateJobStatus(10L);
    }

    @Test void permanentFailuresNeverRetryAndConflictingDuplicatesFail() {
        for (String reason : List.of("SCENE_NOT_FOUND", "OUTPUT_FORMAT_UNSUPPORTED", "ASSET_MISSING", "ASSET_EXTERNAL",
                "PROJECT_INVALID", "BLENDER_EXECUTABLE_INVALID")) {
            fixture(0, AttemptStatus.RUNNING);
            service.fail(30, 1, new FailAttemptRequest(reason, null));
            assertEquals(TaskStatus.FAILED, task.getStatus());
            assertEquals(0, task.getRetryCount());
            assertThrows(BusinessException.class, () -> service.fail(30, 1, new FailAttemptRequest("RENDER_ERROR", null)));
        }
    }

    @Test void rejectsExpiredWrongWorkerRevokedCancellingAndInterruptedFailures() {
        var request = new FailAttemptRequest("RENDER_ERROR", null);
        assertThrows(BusinessException.class, () -> service.fail(30, 2, request));
        attempt.renewLease(NOW);
        assertThrows(BusinessException.class, () -> service.fail(30, 1, request));
        attempt.renewLease(NOW.plusSeconds(60));
        assertThrows(BusinessException.class, () -> service.fail(30, 1, new FailAttemptRequest("EXECUTION_INTERRUPTED", null)));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job(JobStatus.CANCELLING)));
        assertThrows(BusinessException.class, () -> service.fail(30, 1, request));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job(JobStatus.RUNNING)));
        ReflectionTestUtils.setField(task, "currentAttemptId", 31L);
        assertThrows(BusinessException.class, () -> service.fail(30, 1, request));
        assertEquals(TaskStatus.RUNNING, task.getStatus());
        verifyNoInteractions(jobService);
    }

    @Test void preservesExecutionDiagnosticsAndRejectsDifferentFailure() {
        attempt.recordExecution(100, 1, "RENDER_ERROR", "원본 오류", NOW);
        assertThrows(BusinessException.class, () -> service.fail(30, 1, new FailAttemptRequest("RENDER_ERROR", "다른 오류")));
        service.fail(30, 1, new FailAttemptRequest("RENDER_ERROR", "원본 오류"));
        assertEquals(100L, attempt.getExecutionDurationMillis());
        assertEquals(NOW, attempt.getExecutionReportedAt());
    }

    @Test void acceptedFailureRemainsIdempotentAfterLeaseExpiryAndJobTermination() {
        var request = new FailAttemptRequest("ASSET_MISSING", "누락 에셋");
        service.fail(30, 1, request);
        attempt.renewLease(NOW.minusSeconds(1));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job(JobStatus.FAILED)));
        service.fail(30, 1, request);
        assertEquals(NOW, attempt.getFinishedAt());
        assertEquals(0, task.getRetryCount());
        verify(jobService, times(1)).aggregateJobStatus(10L);
        assertThrows(BusinessException.class, () -> service.fail(30, 2, request));
    }

    @Test void retryResetsOnlyFailedTasksAndRejectsActiveJob() {
        assertThrows(BusinessException.class, () -> service.retry(10));
        for (JobStatus status : List.of(JobStatus.FAILED, JobStatus.PARTIALLY_COMPLETED)) {
            when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job(status)));
            Task failedTask = new Task(10L, 1, TaskStatus.FAILED, 2, 3, 30L, NOW, NOW);
            when(taskRepository.findByJobIdAndStatus(10, TaskStatus.FAILED)).thenReturn(List.of(failedTask));
            service.retry(10);
            assertEquals(3, failedTask.getExecutionRound());
            assertEquals(0, failedTask.getRetryCount());
            assertEquals(TaskStatus.PENDING, failedTask.getStatus());
            assertNull(failedTask.getCurrentAttemptId());
            assertNull(failedTask.getRetryAvailableAt());
        }
    }

    @Test void validatesHttpAndReturnsDocumentedStatus() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new TaskController(mock(TaskService.class), mock(AttemptQueryService.class), service, mock(TaskCancellationService.class)),
                new InternalTaskController(mock(TaskAssignmentService.class), mock(AttemptExecutionService.class), service, mock(TaskCancellationService.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        for (String body : List.of("{}", "{\"failureReason\":42}", "{\"failureReason\":\"\"}",
                "{\"failureReason\":\"RENDER_ERROR\",\"errorMessage\":1}")) {
            mvc.perform(post("/api/v1/internal/attempts/30/fail").header("X-Worker-Id", "1")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/v1/internal/attempts/30/fail").header("X-Worker-Id", "1.0")
                .contentType("application/json").content("{\"failureReason\":\"RENDER_ERROR\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/internal/attempts/30/fail").header("X-Worker-Id", "1")
                .contentType("application/json").content("{\"failureReason\":\"RENDER_ERROR\"}"))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/jobs/10/retry")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_RETRY_NOT_ALLOWED"));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job(JobStatus.FAILED)));
        fixture(0, AttemptStatus.RUNNING);
        task.fail(false, NOW, NOW);
        when(taskRepository.findByJobIdAndStatus(10, TaskStatus.FAILED)).thenReturn(List.of(task));
        mvc.perform(post("/api/v1/jobs/10/retry")).andExpect(status().isAccepted());
    }
}
