package io.rendergrid.server.domain.job;

import io.rendergrid.server.common.config.PaginationConfiguration.StrictPageableResolver;
import io.rendergrid.server.common.exception.*;
import io.rendergrid.server.domain.job.controller.JobController;
import io.rendergrid.server.domain.job.dto.*;
import io.rendergrid.server.domain.job.entity.*;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.task.entity.*;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.data.domain.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class JobApiTest {
    JobRepository jobRepository;
    TaskRepository taskRepository;
    BlenderMetadataAnalyzer blenderMetadataAnalyzer;
    PlatformTransactionManager transactionManager;
    JobService jobService;
    MockMvc mvc;
    private static final String REQUEST = """
            {"projectId":1,"blendFile":"main.blend","sceneName":"Scene","startFrame":-1,"endFrame":1}
            """;

    @BeforeEach
    void setup() throws Exception {
        jobRepository = mock(JobRepository.class);
        taskRepository = mock(TaskRepository.class);
        blenderMetadataAnalyzer = mock(BlenderMetadataAnalyzer.class);
        transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(blenderMetadataAnalyzer.analyze(1L, "main.blend")).thenReturn(new SceneMetadataResponse(
                List.of(new SceneMetadataResponse.Scene("Scene", 1, 120)),
                List.of(new SceneMetadataResponse.AssetDiagnostic("ASSET_MISSING", "//missing.png", "에셋이 없습니다."))));
        when(jobRepository.save(any())).thenAnswer(invocation -> {
            Job job = invocation.getArgument(0);
            var field = Job.class.getDeclaredField("id");
            field.setAccessible(true);
            field.set(job, 10L);
            return job;
        });
        jobService = new JobService(jobRepository, taskRepository, blenderMetadataAnalyzer, transactionManager);
        mvc = MockMvcBuilders.standaloneSetup(new JobController(jobService))
                .setCustomArgumentResolvers(new StrictPageableResolver())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void createsInclusiveFramesWithInitialStateAndAllowsDiagnosticWarnings() throws Exception {
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isCreated()).andExpect(header().string("Location", "/api/v1/jobs/10"))
                .andExpect(jsonPath("$.totalTasks").value(3)).andExpect(jsonPath("$.status").value("PENDING"));
        verify(taskRepository).saveAll(argThat(tasks -> {
            List<Task> taskList = new ArrayList<>();
            tasks.forEach(taskList::add);
            assertEquals(List.of(-1, 0, 1), taskList.stream().map(Task::getFrameNumber).toList());
            assertTrue(taskList.stream().allMatch(task -> task.getJobId() == 10L && task.getStatus() == TaskStatus.PENDING
                    && task.getExecutionRound() == 1 && task.getRetryCount() == 0 && task.getCurrentAttemptId() == null));
            return true;
        }));
        verify(transactionManager).commit(any());
    }

    @Test
    void rejectsInvalidFormatsAndRangesBeforeAnalysisOrWrites() throws Exception {
        for (String request : List.of("{}", REQUEST.replace("\"projectId\":1", "\"projectId\":null"),
                REQUEST.replace("\"startFrame\":-1", "\"startFrame\":1.5"),
                REQUEST.replace("\"startFrame\":-1", "\"startFrame\":\"1\""),
                REQUEST.replace("\"startFrame\":-1", "\"startFrame\":2147483648"),
                REQUEST.replace("\"sceneName\":\"Scene\"", "\"sceneName\":123"),
                REQUEST.replace("\"sceneName\":\"Scene\"", "\"sceneName\":\" \""))) {
            mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(request))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        for (int[] frames : new int[][]{{2, 1}, {-1048575, -1048575}, {1048575, 1048575}, {1, 10001}, {Integer.MIN_VALUE, Integer.MAX_VALUE}}) {
            var failure = assertThrows(BusinessException.class, () -> jobService.createJob(
                    new CreateJobRequest(1L, "main.blend", "Scene", frames[0], frames[1])));
            assertEquals("JOB_FRAME_RANGE_INVALID", failure.getErrorCode().getCode());
        }
        verifyNoInteractions(blenderMetadataAnalyzer, jobRepository, taskRepository, transactionManager);
    }

    @Test
    void acceptsSingleAndMaximumFrameRangesIncludingBoundaryFrames() throws Exception {
        for (int[] frames : new int[][]{{-1048574, -1048574}, {1048574, 1048574}, {1, 10000}}) {
            assertEquals((long) frames[1] - frames[0] + 1, jobService.createJob(
                    new CreateJobRequest(1L, "main.blend", "Scene", frames[0], frames[1])).totalTasks());
        }
    }

    @Test
    void rejectsUnknownSceneProjectAndFileWithoutWriting() throws Exception {
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(REQUEST.replace("\"Scene\"", "\"Missing\"")))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("JOB_SCENE_NOT_FOUND"));
        when(blenderMetadataAnalyzer.analyze(1L, "main.blend")).thenThrow(new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND));
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PROJECT_NOT_FOUND"));
        doThrow(new BusinessException(ProjectErrorCode.PROJECT_BLEND_SELECTION_INVALID)).when(blenderMetadataAnalyzer).analyze(1L, "main.blend");
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("PROJECT_BLEND_SELECTION_INVALID"));
        verifyNoInteractions(jobRepository, taskRepository, transactionManager);
    }

    @Test
    void rollsBackTaskStorageFailureAndDoesNotExposeDetails() throws Exception {
        when(taskRepository.saveAll(any())).thenThrow(new IllegalStateException("내부 DB 정보"));
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(jsonPath("$.message").value("서버 내부 오류가 발생했습니다."));
        verify(transactionManager).rollback(any());
        verify(transactionManager, never()).commit(any());
    }

    @Test
    void usesPageableWithDefaultsAndFixedOrderingAndRejectsInvalidPagination() throws Exception {
        when(jobRepository.findAll(any(Pageable.class))).thenAnswer(invocation -> new PageImpl<Job>(List.of(), invocation.getArgument(0), 0));
        mvc.perform(get("/api/v1/jobs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty()).andExpect(jsonPath("$.size").value(20));
        mvc.perform(get("/api/v1/jobs").param("page", "2").param("size", "5").param("sort", "sceneName,asc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page").value(2)).andExpect(jsonPath("$.size").value(5));
        verify(jobRepository).findAll(PageRequest.of(2, 5, Sort.by(Sort.Direction.DESC, "id")));
        for (String[] invalid : new String[][]{{"page", "-1"}, {"page", "x"}, {"page", "2147483648"},
                {"size", "0"}, {"size", "101"}, {"size", ""}}) {
            mvc.perform(get("/api/v1/jobs").param(invalid[0], invalid[1]))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
    }

    @Test
    void returnsDetailedJobCountsAndOrderedTaskPage() throws Exception {
        Instant now = Instant.parse("2026-11-02T00:00:00Z");
        Job job = jobRepository.save(new Job(1L, "main.blend", "Scene", 1, 8, JobStatus.RUNNING, now, now, null));
        when(jobRepository.findById(10L)).thenReturn(Optional.of(job));
        List<TaskRepository.StatusCount> counts = new ArrayList<>();
        for (TaskStatus taskStatus : List.of(TaskStatus.COMPLETED, TaskStatus.FAILED, TaskStatus.RUNNING, TaskStatus.PENDING)) {
            var count = mock(TaskRepository.StatusCount.class);
            when(count.getJobId()).thenReturn(10L);
            when(count.getStatus()).thenReturn(taskStatus);
            when(count.getTaskCount()).thenReturn(taskStatus == TaskStatus.COMPLETED || taskStatus == TaskStatus.PENDING ? 3L : 1L);
            counts.add(count);
        }
        when(taskRepository.countByJobIds(List.of(10L))).thenReturn(counts);
        mvc.perform(get("/api/v1/jobs/10")).andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").value(1)).andExpect(jsonPath("$.blendFile").value("main.blend"))
                .andExpect(jsonPath("$.sceneName").value("Scene")).andExpect(jsonPath("$.startFrame").value(1))
                .andExpect(jsonPath("$.endFrame").value(8)).andExpect(jsonPath("$.createdAt").value(now.toString()))
                .andExpect(jsonPath("$.totalTasks").value(8)).andExpect(jsonPath("$.completedTasks").value(3))
                .andExpect(jsonPath("$.failedTasks").value(1)).andExpect(jsonPath("$.runningTasks").value(1))
                .andExpect(jsonPath("$.pendingTasks").value(3)).andExpect(jsonPath("$.cancelledTasks").value(0))
                .andExpect(jsonPath("$.progressPercent").value(37.5));
        Task task = new Task(10L, 3, TaskStatus.PENDING, 2, 1, null, now, now);
        var field = Task.class.getDeclaredField("id");
        field.setAccessible(true);
        field.set(task, 101L);
        when(taskRepository.findByJobId(eq(10L), any())).thenAnswer(invocation -> new PageImpl<>(List.of(task), invocation.getArgument(1), 8));
        mvc.perform(get("/api/v1/jobs/10/tasks").param("page", "1").param("size", "2").param("sort", "id,desc"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(8))
                .andExpect(jsonPath("$.items[0].id").value(101)).andExpect(jsonPath("$.items[0].frameNumber").value(3))
                .andExpect(jsonPath("$.items[0].status").value("PENDING"))
                .andExpect(jsonPath("$.items[0].executionRound").value(2)).andExpect(jsonPath("$.items[0].retryCount").value(1));
        verify(taskRepository).findByJobId(10L, PageRequest.of(1, 2, Sort.by("frameNumber")));
    }

    @Test
    void returnsNotFoundForDetailAndTaskList() throws Exception {
        mvc.perform(get("/api/v1/jobs/123")).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
        mvc.perform(get("/api/v1/jobs/123/tasks")).andExpect(status().isNotFound());
        verifyNoInteractions(taskRepository);
    }
}
