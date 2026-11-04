package io.rendergrid.server.domain.task;

import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.common.config.PaginationConfiguration.StrictPageableResolver;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.controller.TaskController;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.service.AttemptQueryService;
import io.rendergrid.server.domain.task.service.TaskService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AttemptQueryTest {
    @TempDir Path directory;
    private JobRepository jobRepository;
    private TaskRepository taskRepository;
    private TaskAttemptRepository taskAttemptRepository;
    private AttemptQueryService attemptQueryService;
    private MockMvc mockMvc;

    @BeforeEach
    void setup() throws Exception {
        jobRepository = mock(JobRepository.class);
        taskRepository = mock(TaskRepository.class);
        taskAttemptRepository = mock(TaskAttemptRepository.class);
        attemptQueryService = new AttemptQueryService(jobRepository, taskRepository, taskAttemptRepository,
                new OutputStorage(new RenderGridProperties(directory, directory, directory, "blender"), new OutputValidator()));
        mockMvc = MockMvcBuilders.standaloneSetup(new TaskController(mock(TaskService.class), attemptQueryService, mock(TaskFailureService.class), mock(TaskCancellationService.class)))
                .setCustomArgumentResolvers(new StrictPageableResolver())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(jobRepository.existsById(1L)).thenReturn(true);
        when(taskRepository.findById(2L)).thenReturn(Optional.of(new Task(1L, 1, TaskStatus.FAILED, 1, 3, null, Instant.now(), Instant.now())));
        TaskAttempt attempt = new TaskAttempt(2L, 4L, 1, 4, AttemptStatus.FAILED, Instant.now(), Instant.now(), null, null, "RENDER_FAILED", "실행 실패");
        var idField = TaskAttempt.class.getDeclaredField("id");
        idField.setAccessible(true);
        idField.set(attempt, 3L);
        when(taskAttemptRepository.findById(3L)).thenReturn(Optional.of(attempt));
        when(taskAttemptRepository.findByTaskId(eq(2L), any())).thenAnswer(invocation -> new PageImpl<>(List.of(attempt), invocation.getArgument(1), 4));
    }

    @Test
    void returnsHistoryAndFixedDescendingOrder() throws Exception {
        mockMvc.perform(get("/api/v1/jobs/1/tasks/2/attempts").param("page", "1").param("size", "2").param("sort", "id,asc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].attemptNumber").value(4))
                .andExpect(jsonPath("$.items[0].failureReason").value("RENDER_FAILED"))
                .andExpect(jsonPath("$.items[0].errorMessage").value("실행 실패"))
                .andExpect(jsonPath("$.totalElements").value(4));
        verify(taskAttemptRepository).findByTaskId(2L, PageRequest.of(1, 2, Sort.by(Sort.Direction.DESC, "attemptNumber")));
    }

    @Test
    void exposesExpiredHistoryWithoutReplacingDiagnostics() throws Exception {
        TaskAttempt attempt = taskAttemptRepository.findById(3L).orElseThrow();
        ReflectionTestUtils.setField(attempt, "status", AttemptStatus.EXPIRED);
        mockMvc.perform(get("/api/v1/jobs/1/tasks/2/attempts"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].status").value("EXPIRED"))
                .andExpect(jsonPath("$.items[0].errorMessage").value("실행 실패"));
    }

    @Test
    void rejectsCrossJobTaskAndCrossTaskAttempt() throws Exception {
        mockMvc.perform(get("/api/v1/jobs/99/tasks/2/attempts")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
        when(jobRepository.existsById(99L)).thenReturn(true);
        mockMvc.perform(get("/api/v1/jobs/99/tasks/2/attempts")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        when(taskRepository.findById(99L)).thenReturn(Optional.of(new Task(1L, 2, TaskStatus.FAILED, 1, 0, null, Instant.now(), Instant.now())));
        mockMvc.perform(get("/api/v1/jobs/1/tasks/99/attempts/3/log")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ATTEMPT_NOT_FOUND"));
        when(taskRepository.findById(99L)).thenReturn(Optional.empty());
        mockMvc.perform(get("/api/v1/jobs/1/tasks/99/attempts")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        mockMvc.perform(get("/api/v1/jobs/1/tasks/2/attempts/99/log")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ATTEMPT_NOT_FOUND"));
        verify(taskAttemptRepository, never()).findByTaskId(anyLong(), any());
    }

    @Test
    void rejectsInvalidPagination() throws Exception {
        for (String size : List.of("0", "101", "x")) {
            mockMvc.perform(get("/api/v1/jobs/1/tasks/2/attempts").param("size", size)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(jobRepository, taskRepository, taskAttemptRepository);
    }

    @Test
    void rejectsNonPositiveIdsBeforeQueryingRepositories() throws Exception {
        for (String path : List.of("/jobs/0/tasks/2/attempts", "/jobs/1/tasks/-1/attempts", "/jobs/1/tasks/2/attempts/0/log")) {
            mockMvc.perform(get("/api/v1" + path)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        verifyNoInteractions(jobRepository, taskRepository, taskAttemptRepository);
    }

    @Test
    void readsUtf8TailWithoutChangingOriginalAndEscapesAsJsonText() throws Exception {
        Path logsDirectory = Files.createDirectories(directory.resolve("attempt-logs"));
        Path logPath = logsDirectory.resolve("3.log");
        String original = "앞".repeat(30000) + "<script>alert('x')</script>끝";
        Files.writeString(logPath, original);
        var log = attemptQueryService.getLog(1, 2, 3);
        assertThat(log.truncated()).isTrue();
        assertThat(log.text()).endsWith("<script>alert('x')</script>끝").doesNotContain("�");
        assertThat(log.text().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(65536);
        assertThat(Files.readString(logPath)).isEqualTo(original);
        mockMvc.perform(get("/api/v1/jobs/1/tasks/2/attempts/3/log")).andExpect(status().isOk()).andExpect(jsonPath("$.truncated").value(true));
    }

    @Test
    void distinguishesMissingAndEmptyLog() throws Exception {
        mockMvc.perform(get("/api/v1/jobs/1/tasks/2/attempts/3/log")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ATTEMPT_LOG_NOT_FOUND"));
        Files.createDirectories(directory.resolve("attempt-logs"));
        Files.writeString(directory.resolve("attempt-logs/3.log"), "");
        mockMvc.perform(get("/api/v1/jobs/1/tasks/2/attempts/3/log")).andExpect(status().isOk())
                .andExpect(jsonPath("$.text").value("")).andExpect(jsonPath("$.truncated").value(false));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void refusesLogFileAndDirectorySymbolicLinks() throws Exception {
        Path outside = Files.writeString(directory.resolve("outside.log"), "보존할 로그");
        Path logsDirectory = Files.createDirectories(directory.resolve("attempt-logs"));
        Path logLink = Files.createSymbolicLink(logsDirectory.resolve("3.log"), outside);
        assertThrows(IOException.class, () -> attemptQueryService.getLog(1, 2, 3));
        Files.delete(logLink);
        Files.delete(logsDirectory);
        Path outsideDirectory = Files.createDirectory(directory.resolve("outside"));
        Files.writeString(outsideDirectory.resolve("3.log"), "외부 로그");
        Files.createSymbolicLink(logsDirectory, outsideDirectory);
        assertThrows(IOException.class, () -> attemptQueryService.getLog(1, 2, 3));
    }
}
