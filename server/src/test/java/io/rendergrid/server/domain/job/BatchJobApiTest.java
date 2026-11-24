package io.rendergrid.server.domain.job;

import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.job.controller.JobController;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.service.SchedulingRequested;
import java.time.Instant;
import tools.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BatchJobApiTest {
    private final JobRepository jobRepository = mock(JobRepository.class);
    private final TaskRepository taskRepository = mock(TaskRepository.class);
    private final MetadataAnalysisService metadataAnalysisService = mock(MetadataAnalysisService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
    private MockMvc mvc;
    private static final String VALID = """
            {"projectId":1,"blendFile":"main.blend","scenes":[
                {"sceneName":"Second","startFrame":-1,"endFrame":1},
                {"sceneName":"First","startFrame":5,"endFrame":6}]}
            """;

    @BeforeEach void setup() throws Exception {
        var projectRepository = mock(ProjectRepository.class);
        when(projectRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(new Project("fixture", "fixture/archive.zip", Instant.now())));
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var ids = new AtomicLong();
        when(jobRepository.save(any())).thenAnswer(call -> {
            Job job = call.getArgument(0); var field = Job.class.getDeclaredField("id"); field.setAccessible(true); field.set(job, ids.incrementAndGet()); return job;
        });
        when(metadataAnalysisService.getScenes(1, "main.blend")).thenReturn(new SceneMetadataResponse(List.of(
                new SceneMetadataResponse.Scene("First", 1, 3), new SceneMetadataResponse.Scene("Second", 1, 3)), List.of()));
        mvc = MockMvcBuilders.standaloneSetup(new JobController(new JobService(jobRepository, taskRepository, metadataAnalysisService,
                transactionManager, projectRepository, eventPublisher))).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test void createsInInputOrderWithOneSnapshotAndOneEvent() throws Exception {
        mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isCreated()).andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.totalTasks").value(5)).andExpect(jsonPath("$.jobs[0].sceneName").value("Second"))
                .andExpect(jsonPath("$.jobs[0].totalTasks").value(3)).andExpect(jsonPath("$.jobs[1].sceneName").value("First"));
        verify(metadataAnalysisService, times(1)).getScenes(1, "main.blend");
        verify(eventPublisher, times(1)).publishEvent(any(SchedulingRequested.class));
    }

    @Test void rejectsMalformedTypesAndNullItemsWithoutWriting() throws Exception {
        for (String value : List.of("{}", VALID.replace("\"projectId\":1", "\"projectId\":\"1\""),
                VALID.replace("\"startFrame\":-1", "\"startFrame\":1.5"), VALID.replace("\"startFrame\":-1", "\"startFrame\":\"1\""),
                VALID.replace("\"endFrame\":1", "\"endFrame\":2147483648"), VALID.replace("\"sceneName\":\"First\"", "\"sceneName\":3"),
                "{\"projectId\":1,\"blendFile\":\"main.blend\",\"scenes\":[null]}")) {
            mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON).content(value)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(jobRepository, taskRepository, metadataAnalysisService, eventPublisher);
    }

    @Test void rejectsCountDuplicateAndAggregateLimitBeforeTransaction() throws Exception {
        String item = "{\"sceneName\":\"S%d\",\"startFrame\":1,\"endFrame\":%d}";
        for (String scenes : List.of("[]", "[" + String.join(",", IntStream.range(0, 11).mapToObj(i -> item.formatted(i, 1)).toList()) + "]")) {
            mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"projectId\":1,\"blendFile\":\"main.blend\",\"scenes\":" + scenes + "}"))
                    .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("JOB_BATCH_SCENE_LIMIT_EXCEEDED"));
        }
        mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON).content(VALID.replace("First", "Second")))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("JOB_BATCH_DUPLICATE_SCENE"));
        mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON).content(VALID.replace("\"startFrame\":-1,\"endFrame\":1", "\"startFrame\":1,\"endFrame\":10000")))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("JOB_BATCH_TASK_LIMIT_EXCEEDED"));
        verifyNoInteractions(transactionManager, metadataAnalysisService, jobRepository, taskRepository, eventPublisher);
    }

    @Test void unknownLaterSceneNeverWritesEarlierJobOrPublishesEvent() throws Exception {
        mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON).content(VALID.replace("First", "Missing")))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("JOB_SCENE_NOT_FOUND"));
        verifyNoInteractions(jobRepository, taskRepository, eventPublisher);
        verify(transactionManager).rollback(any());
    }

    @Test void storageFailureRollsBackWithoutPublishingEvent() throws Exception {
        doThrow(new IllegalStateException("내부 DB 실패 검증")).when(taskRepository).saveAll(any());
        mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.message").value("서버 내부 오류가 발생했습니다."));
        verify(eventPublisher, never()).publishEvent(any(SchedulingRequested.class));
        verify(transactionManager).rollback(any());
    }
    @Test void rejectsPrefixTypesAndValuesBeforeWriting() throws Exception {
        for (String value : List.of("123", "true", "[]", "{}")) {
            mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON)
                .content(VALID.replace("\"sceneName\":\"First\"", "\"outputPrefix\":" + value + ",\"sceneName\":\"First\"")))
                .andExpect(status().isBadRequest());
        }
        for (String value : List.of(" ", "a".repeat(65), "CON", "cOm1", "LPT9", "한글", "../x", "a/b", "a\\b", "a\n", "a\r", "a\t", "a.b")) {
            String json = JsonMapper.builder().build().writeValueAsString(value);
            mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON)
                .content(VALID.replace("\"sceneName\":\"First\"", "\"outputPrefix\":" + json + ",\"sceneName\":\"First\"")))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("JOB_OUTPUT_PREFIX_INVALID"));
        }
        verifyNoInteractions(jobRepository, taskRepository, eventPublisher);
    }
    @Test void acceptsOptionalPrefixesAndLegalNames() throws Exception {
        for (String json : List.of("null", "\"\"", "\"EJD_001\"", "\"COM0\"", "\"COM10\"", "\"CON_\"", "\"" + "a".repeat(64) + "\"")) {
            mvc.perform(post("/api/v1/jobs/batch").contentType(MediaType.APPLICATION_JSON)
                .content(VALID.replace("\"sceneName\":\"First\"", "\"outputPrefix\":" + json + ",\"sceneName\":\"First\"")))
                .andExpect(status().isCreated());
        }
    }

    @Test void singleApiAcceptsLegacyAndNamedRequestsAndRejectsNonStrings() throws Exception {
        String body = "{\"projectId\":1,\"blendFile\":\"main.blend\",\"sceneName\":\"First\",\"startFrame\":1,\"endFrame\":1%s}";
        for (String prefix : List.of("", ",\"outputPrefix\":null", ",\"outputPrefix\":\"\"", ",\"outputPrefix\":\"EJD_001\""))
            mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(body.formatted(prefix))).andExpect(status().isCreated());
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(body.formatted(",\"outputPrefix\":false"))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(body.formatted(",\"outputPrefix\":\" \""))).andExpect(status().isUnprocessableEntity());
    }

}
