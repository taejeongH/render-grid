package io.rendergrid.server.domain.task;

import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.controller.InternalTaskController;
import io.rendergrid.server.domain.task.dto.ExecutionReportRequest;
import io.rendergrid.server.domain.task.dto.MemoryUsage;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.service.AttemptExecutionService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AttemptExecutionServiceTest {
    @Test void memoryEvidenceIsIdempotentAndCannotBeReplacedByAnotherPeak() {
        var usage = new MemoryUsage(1024, 1100, 1, 1);
        var report = new ExecutionReportRequest(100L, 137, "MEMORY_LIMIT_EXCEEDED", "메모리 부족", usage);
        service.report(30, 1, report);
        service.report(30, 1, report);
        assertEquals(1100L, attempt.getMemoryPeakBytes());
        assertThrows(BusinessException.class, () -> service.report(30, 1, new ExecutionReportRequest(100L, 137,
                "MEMORY_LIMIT_EXCEEDED", "메모리 부족", new MemoryUsage(1024, 1200, 1, 1))));
        assertEquals(1100L, attempt.getMemoryPeakBytes());
    }

    static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");
    @TempDir Path directory;
    JobRepository jobRepository = mock(JobRepository.class);
    TaskRepository taskRepository = mock(TaskRepository.class);
    TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
    AttemptExecutionService service;
    TaskAttempt attempt;

    @BeforeEach void setup() {
        service = new AttemptExecutionService(jobRepository, taskRepository, taskAttemptRepository,
                Clock.fixed(NOW, ZoneOffset.UTC), new OutputStorage(new RenderGridProperties(directory, directory, directory, "blender"), new OutputValidator()));
        when(taskAttemptRepository.findJobIds(List.of(30L))).thenReturn(List.of(10L));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(new Job(1L, "scene.blend", "Scene", 1, 1,
                JobStatus.RUNNING, NOW, NOW, null)));
        when(taskRepository.findById(20L)).thenReturn(Optional.of(new Task(10L, 1, TaskStatus.RUNNING, 1, 0, 30L, NOW, NOW)));
        attempt = new TaskAttempt(20L, 1L, 1, 1, AttemptStatus.RUNNING, NOW.plusSeconds(60), NOW, NOW, null, null, null);
        when(taskAttemptRepository.findById(30L)).thenReturn(Optional.of(attempt));
    }

    @Test void recordsIdempotentlyWithoutCompletingOrRenewingAndRejectsConflictingReport() {
        var report = new ExecutionReportRequest(100L, 0, null, null);
        service.report(30, 1, report);
        service.report(30, 1, report);
        assertEquals(100L, attempt.getExecutionDurationMillis());
        assertEquals(0, attempt.getProcessExitCode());
        assertEquals(NOW, attempt.getExecutionReportedAt());
        assertEquals(AttemptStatus.RUNNING, attempt.getStatus());
        assertNull(attempt.getFinishedAt());
        assertEquals(NOW.plusSeconds(60), attempt.getLeaseExpiresAt());
        assertEquals("TASK_EXECUTION_REPORT_CONFLICT", assertThrows(BusinessException.class,
                () -> service.report(30, 1, new ExecutionReportRequest(101L, 1, "RENDER_ERROR", "실행 실패"))).getErrorCode().getCode());
        assertEquals(100L, attempt.getExecutionDurationMillis());
    }

    @Test void rejectsWrongWorkerRevokedExpiredAndCancellingReportsWithoutMutating() {
        var report = new ExecutionReportRequest(1L, null, "BLENDER_START_FAILED", "실행 파일을 열 수 없습니다.");
        assertThrows(BusinessException.class, () -> service.report(30, 2, report));
        attempt.renewLease(NOW);
        assertThrows(BusinessException.class, () -> service.report(30, 1, report));
        attempt.renewLease(NOW.plusSeconds(60));
        when(taskRepository.findById(20L)).thenReturn(Optional.of(new Task(10L, 1, TaskStatus.RUNNING, 1, 0, 31L, NOW, NOW)));
        assertThrows(BusinessException.class, () -> service.report(30, 1, report));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(new Job(1L, "scene.blend", "Scene", 1, 1,
                JobStatus.CANCELLING, NOW, NOW, null)));
        assertThrows(BusinessException.class, () -> service.report(30, 1, report));
        assertNull(attempt.getExecutionReportedAt());
    }

    @Test void storesImmutableLogAndPreservesOriginalOnRepeatConflictAndInterruptedUpload() throws Exception {
        byte[] data = "Blender 원본 오류\n".getBytes(StandardCharsets.UTF_8);
        service.storeLog(30, 1, new ByteArrayInputStream(data));
        service.storeLog(30, 1, new ByteArrayInputStream(data));
        assertThrows(BusinessException.class, () -> service.storeLog(30, 1, new ByteArrayInputStream(new byte[]{1})));
        IOException original = new IOException("전송 중단");
        assertSame(original, assertThrows(IOException.class, () -> service.storeLog(30, 1, new InputStream() {
            @Override public int read() throws IOException { throw original; }
        })));
        assertArrayEquals(data, Files.readAllBytes(directory.resolve("attempt-logs/30.log")));
        try (var files = Files.list(directory.resolve("attempt-logs"))) { assertEquals(1, files.count()); }
    }

    @Test void bindsJsonBinaryAndHeadersThroughHttpAndHidesInternalErrors() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new InternalTaskController(mock(TaskAssignmentService.class), service, mock(TaskFailureService.class), mock(TaskCancellationService.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(put("/api/v1/internal/attempts/30/log").header("X-Worker-Id", "1")
                .contentType("application/octet-stream").content("원본 로그")).andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/internal/attempts/30/execution").header("X-Worker-Id", "1")
                .contentType("application/json").content("{\"durationMillis\":50,\"exitCode\":0}"))
                .andExpect(status().isNoContent());
        for (String body : List.of("{}", "{\"durationMillis\":-1,\"exitCode\":0}", "{\"durationMillis\":5}",
                "{\"durationMillis\":5,\"exitCode\":1}", "{\"durationMillis\":\"5\",\"exitCode\":0}",
                "{\"durationMillis\":1.5,\"exitCode\":0}", "{\"durationMillis\":1,\"exitCode\":2147483648}",
                "{\"durationMillis\":1,\"exitCode\":0,\"failureReason\":42}")) {
            mvc.perform(post("/api/v1/internal/attempts/30/execution").header("X-Worker-Id", "1")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/v1/internal/attempts/30/execution").header("X-Worker-Id", "2")
                .contentType("application/json").content("{\"durationMillis\":50,\"exitCode\":0}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TASK_OWNERSHIP_INVALID"));
        mvc.perform(put("/api/v1/internal/attempts/30/log").header("X-Worker-Id", "-1")
                .contentType("application/octet-stream").content("로그")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/v1/internal/attempts/30/log").header("X-Worker-Id", "1")
                .contentType("application/octet-stream").content("다른 로그")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TASK_EXECUTION_REPORT_CONFLICT"));
    }
}
