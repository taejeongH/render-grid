package io.rendergrid.server.domain.task;

import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.common.config.PaginationConfiguration.StrictPageableResolver;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.controller.TaskController;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.service.TaskService;
import io.rendergrid.server.domain.task.service.AttemptQueryService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TaskApiTest {
    private JobRepository jobRepository;
    private TaskRepository taskRepository;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        jobRepository = mock(JobRepository.class);
        taskRepository = mock(TaskRepository.class);
        mvc = MockMvcBuilders.standaloneSetup(new TaskController(new TaskService(taskRepository, jobRepository), mock(AttemptQueryService.class), mock(TaskFailureService.class), mock(TaskCancellationService.class)))
                .setCustomArgumentResolvers(new StrictPageableResolver())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void returnsOrderedTaskPageAtExistingJobUrl() throws Exception {
        Instant now = Instant.parse("2026-11-02T00:00:00Z");
        Task task = new Task(10L, 3, TaskStatus.PENDING, 2, 1, null, now, now);
        var field = Task.class.getDeclaredField("id");
        field.setAccessible(true);
        field.set(task, 101L);
        when(jobRepository.existsById(10L)).thenReturn(true);
        when(taskRepository.findByJobId(eq(10L), any())).thenAnswer(invocation -> new PageImpl<>(List.of(task), invocation.getArgument(1), 8));
        mvc.perform(get("/api/v1/jobs/10/tasks").param("page", "1").param("size", "2").param("sort", "id,desc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(8)).andExpect(jsonPath("$.totalPages").value(4))
                .andExpect(jsonPath("$.items[0].id").value(101)).andExpect(jsonPath("$.items[0].frameNumber").value(3))
                .andExpect(jsonPath("$.items[0].status").value("PENDING"))
                .andExpect(jsonPath("$.items[0].executionRound").value(2)).andExpect(jsonPath("$.items[0].retryCount").value(1));
        verify(taskRepository).findByJobId(10L, PageRequest.of(1, 2, Sort.by("frameNumber")));
    }

    @Test
    void rejectsUnknownJobBeforeQueryingTasks() throws Exception {
        mvc.perform(get("/api/v1/jobs/123/tasks"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
        verifyNoInteractions(taskRepository);
    }

    @Test
    void returnsEmptyPageWithDefaultPagination() throws Exception {
        when(jobRepository.existsById(10L)).thenReturn(true);
        when(taskRepository.findByJobId(eq(10L), any())).thenAnswer(invocation -> new PageImpl<Task>(List.of(), invocation.getArgument(1), 0));
        mvc.perform(get("/api/v1/jobs/10/tasks")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty()).andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20)).andExpect(jsonPath("$.totalElements").value(0));
        verify(taskRepository).findByJobId(10L, PageRequest.of(0, 20, Sort.by("frameNumber")));
    }

    @Test
    void rejectsInvalidPaginationBeforeAccessingRepositories() throws Exception {
        for (String[] invalid : new String[][]{{"page", "-1"}, {"page", "x"}, {"size", "0"}, {"size", "101"}}) {
            mvc.perform(get("/api/v1/jobs/10/tasks").param(invalid[0], invalid[1]))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        verifyNoInteractions(jobRepository, taskRepository);
    }
}
