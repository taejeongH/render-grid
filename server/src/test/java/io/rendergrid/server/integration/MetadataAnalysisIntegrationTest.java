package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.dto.CreateJobRequest;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.exception.MetadataErrorCode;
import io.rendergrid.server.domain.metadata.repository.MetadataAnalysisRepository;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisWorker;
import io.rendergrid.server.common.config.MetadataQueueProperties;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectAnalysisUseService;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

@Tag("postgres")
class MetadataAnalysisIntegrationTest {
    @Configuration(proxyBeanMethods = false)
    @Profile("metadata-queue-test")
    static class AnalyzerOverride {
        @Bean @Primary BlenderMetadataAnalyzer testAnalyzer() { return mock(BlenderMetadataAnalyzer.class); }
    }
    private static final String SCHEMA = "rg_metadata_" + UUID.randomUUID().toString().replace("-", "");
    private static ConfigurableApplicationContext context;
    private static Path directory;
    private static ConfigurableApplicationContext open() {
        return new SpringApplicationBuilder(ServerApplication.class, AnalyzerOverride.class).profiles("metadata-queue-test")
                .web(WebApplicationType.NONE).initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("metadata", Map.ofEntries(
                        Map.entry("rendergrid.worker.api-token", "test-token"),
                        Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")),
                        Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                        Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                        Map.entry("spring.datasource.hikari.schema", SCHEMA), Map.entry("spring.flyway.default-schema", SCHEMA),
                        Map.entry("spring.jpa.properties.hibernate.default_schema", SCHEMA),
                        Map.entry("rendergrid.projects-directory", directory.resolve("projects").toString()),
                        Map.entry("rendergrid.outputs-directory", directory.resolve("outputs").toString()),
                        Map.entry("rendergrid.analysis-directory", directory.resolve("analysis").toString())
                )))).run();
    }
    static <T> T bean(Class<T> type) { return context.getBean(type); }
    static JdbcTemplate jdbc() { return bean(JdbcTemplate.class); }
    static MetadataAnalysisService service() { return bean(MetadataAnalysisService.class); }
    static BlenderMetadataAnalyzer analyzer() { return bean(BlenderMetadataAnalyzer.class); }
    static SceneMetadataResponse result(String scene) {
        return new SceneMetadataResponse(List.of(new SceneMetadataResponse.Scene(scene, 1, 3)), List.of(), "5.2.3", "script-v1");
    }
    @BeforeAll static void start() throws Exception { directory = Files.createTempDirectory("metadata-queue-"); context = open(); }
    @AfterAll static void stop() { try { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); } finally { context.close(); } }
    @BeforeEach void resetData() throws Exception {
        jdbc().execute("TRUNCATE metadata_analysis, project_analysis_use, project_deletion_file, job_deletion_file, render_output, task_attempt, task, job, project, worker CASCADE");
        reset(analyzer()); when(analyzer().analyze(any(), any())).thenReturn(result("Scene"));
    }
    long project() throws Exception {
        String folder = UUID.randomUUID().toString();
        Path files = Files.createDirectories(directory.resolve("projects/" + folder + "/files"));
        Files.writeString(files.resolve("a.blend"), "fixture"); Files.writeString(files.resolve("b.blend"), "fixture");
        Files.writeString(files.getParent().resolve("archive.zip"), "fixture");
        return bean(ProjectRepository.class).saveAndFlush(new Project("fixture", folder + "/archive.zip", Instant.now())).getId();
    }

    @Test void commitsWithoutExecutingAndDeduplicatesConcurrentRequests() throws Exception {
        long project = project();
        try (var executor = Executors.newFixedThreadPool(8)) {
            var requests = java.util.stream.IntStream.range(0, 16).mapToObj(i -> executor.submit(() -> service().request(project, "a.blend", false))).toList();
            long id = requests.getFirst().get(10, TimeUnit.SECONDS).id();
            for (var request : requests) assertEquals(id, request.get(10, TimeUnit.SECONDS).id());
        }
        assertEquals(1, jdbc().queryForObject("SELECT count(*) FROM metadata_analysis", Integer.class));
        assertEquals("PENDING", service().status(project, "a.blend").status());
        verifyNoInteractions(analyzer());
        for (int i = 0; i < 24; i++) { long another = project(); service().request(another, "a.blend", false); }
        assertEquals(25, jdbc().queryForObject("SELECT count(*) FROM metadata_analysis", Integer.class));
    }

    @Test void storesResultsPerFileAndJobCreationNeverAnalyzes() throws Exception {
        long project = project();
        var a = service().request(project, "a.blend", false); var b = service().request(project, "b.blend", false);
        service().execute(a.id());
        assertEquals("READY", service().status(project, "a.blend").status());
        assertEquals("PENDING", service().status(project, "b.blend").status());
        assertEquals("5.2.3:script-v1", service().status(project, "a.blend").resultVersion());
        assertNotNull(bean(JobService.class).createJob(new CreateJobRequest(project, "a.blend", "Scene", 1, 3)));
        service().request(project, "a.blend", false);
        verify(analyzer(), times(1)).analyze(any(), any());
        assertEquals("METADATA_NOT_READY", assertThrows(BusinessException.class,
                () -> bean(JobService.class).createJob(new CreateJobRequest(project, "b.blend", "Scene", 1, 3))).getErrorCode().getCode());
    }

    @Test void refreshPreservesSuccessWhilePendingAndAfterPermanentFailure() throws Exception {
        long project = project(); var requested = service().request(project, "a.blend", false); service().execute(requested.id());
        when(analyzer().analyze(any(), any())).thenThrow(new BusinessException(MetadataErrorCode.METADATA_INVALID_BLEND));
        service().request(project, "a.blend", true);
        assertEquals("Scene", service().getScenes(project, "a.blend").scenes().getFirst().name());
        service().execute(requested.id());
        var failed = service().status(project, "a.blend");
        assertEquals("FAILED", failed.status()); assertEquals(1, failed.attempts()); assertNotNull(failed.result());
        assertEquals("FAILED", service().request(project, "a.blend", false).status());
        doReturn(result("New")).when(analyzer()).analyze(any(), any());
        service().request(project, "a.blend", true); service().execute(requested.id());
        assertEquals("New", service().getScenes(project, "a.blend").scenes().getFirst().name());
    }

    @Test void transientFailureRetriesAtMostTwiceAndTimeoutIsFinal() throws Exception {
        long project = project(); var requested = service().request(project, "a.blend", false);
        when(analyzer().analyze(any(), any())).thenThrow(new IOException("일시적 시작 실패"));
        for (int attempt = 1; attempt <= 3; attempt++) {
            jdbc().update("UPDATE metadata_analysis SET next_attempt_at = now() - interval '1 second'");
            service().execute(requested.id());
            assertEquals(attempt == 3 ? "FAILED" : "PENDING", service().status(project, "a.blend").status());
            assertEquals(attempt, service().status(project, "a.blend").attempts());
        }
        verify(analyzer(), times(3)).analyze(any(), any());
        service().request(project, "a.blend", true);
        doThrow(new BusinessException(MetadataErrorCode.METADATA_ANALYSIS_TIMEOUT)).when(analyzer()).analyze(any(), any());
        service().execute(requested.id()); assertEquals("FAILED", service().status(project, "a.blend").status());
    }

    @Test void pendingSurvivesContextRestartAndRunningRecoveryWaitsForKnownTermination() throws Exception {
        long project = project(); var pending = service().request(project, "a.blend", false);
        context.close(); context = open(); when(analyzer().analyze(any(), any())).thenReturn(result("Scene"));
        service().execute(pending.id()); assertEquals("READY", service().status(project, "a.blend").status());
        service().request(project, "a.blend", true);
        var previous = UUID.randomUUID();
        // 실제 소유자가 없는 PREPARING은 아직 프로세스가 없다는 영속 증거다.
        jdbc().update("INSERT INTO project_analysis_use(id, project_id, owner_pid, owner_started_at, phase) VALUES (?, ?, 0, ?, 'PREPARING')", previous, project, Timestamp.from(Instant.now()));
        bean(MetadataAnalysisRepository.class).start(pending.id(), previous);
        service().recover(pending.id()); assertEquals("PENDING", service().status(project, "a.blend").status());
        var unknown = UUID.randomUUID();
        jdbc().update("INSERT INTO project_analysis_use(id, project_id, owner_pid, owner_started_at, phase) VALUES (?, ?, 0, ?, 'LAUNCHING')", unknown, project, Timestamp.from(Instant.now()));
        bean(MetadataAnalysisRepository.class).start(pending.id(), unknown);
        service().recover(pending.id());
        assertEquals("ANALYZING", service().status(project, "a.blend").status()); assertTrue(service().status(project, "a.blend").recoveryRequired());
        service().request(project, "b.blend", false);
        var repository = mock(MetadataAnalysisRepository.class, delegatesTo(bean(MetadataAnalysisRepository.class)));
        assertEquals(1, repository.occupiedSlots(Set.of(pending.id())));
        try (var worker = new WorkerResource(new MetadataAnalysisWorker(repository, service(), bean(ProjectAnalysisUseService.class), new MetadataQueueProperties(1), bean(Clock.class)))) {
            worker.value.scan();
            verify(repository, never()).pending(any(), anyInt());
            assertEquals("PENDING", service().status(project, "b.blend").status());
        }
        var unlinked = UUID.randomUUID();
        jdbc().update("INSERT INTO project_analysis_use(id, project_id, owner_pid, owner_started_at, phase) VALUES (?, ?, 0, ?, 'LAUNCHING')", unlinked, project, Timestamp.from(Instant.now()));
        assertEquals(2, repository.occupiedSlots(Set.of(pending.id())));
    }

    @Test void onlyOneSlotRunsAndDuplicateRefreshCannotStartAnotherProcess() throws Exception {
        long project = project(); var a = service().request(project, "a.blend", false); service().request(project, "b.blend", false);
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var active = new AtomicInteger(); var peak = new AtomicInteger();
        when(analyzer().analyze(any(), any())).thenAnswer(call -> {
            peak.accumulateAndGet(active.incrementAndGet(), Math::max); entered.countDown();
            try { assertTrue(release.await(10, TimeUnit.SECONDS)); return result("Scene"); }
            finally { active.decrementAndGet(); }
        });
        try (var worker = new WorkerResource(new MetadataAnalysisWorker(bean(MetadataAnalysisRepository.class), service(), bean(ProjectAnalysisUseService.class), new MetadataQueueProperties(1), bean(Clock.class)))) {
            worker.value.scan(); assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 10; i++) { assertEquals(a.id(), service().request(project, "a.blend", true).id()); worker.value.scan(); }
            assertEquals(1, peak.get()); assertEquals("PENDING", service().status(project, "b.blend").status());
            release.countDown();
        } finally { release.countDown(); }
    }
    private record WorkerResource(MetadataAnalysisWorker value) implements AutoCloseable { @Override public void close() { value.destroy(); } }

    @Test void lateCompletionCannotOverwriteNewExecutionGeneration() throws Exception {
        long project = project(); var request = service().request(project, "a.blend", false);
        var repository = bean(MetadataAnalysisRepository.class);
        UUID oldUse = UUID.randomUUID(); UUID newUse = UUID.randomUUID();
        repository.start(request.id(), oldUse);
        repository.fail(request.id(), oldUse, "METADATA_ANALYSIS_FAILED", false, Instant.now());
        service().request(project, "a.blend", true);
        repository.start(request.id(), newUse);
        repository.complete(request.id(), oldUse, "{}", "old", Instant.now());
        assertEquals(newUse, repository.find(request.id()).useId());
        assertNull(repository.find(request.id()).resultJson());
        assertEquals("ANALYZING", repository.find(request.id()).status());
    }

    @Test void deletionCancelsQueuedAnalysisAndRejectsNewUse() throws Exception {
        long project = project(); service().request(project, "a.blend", false);
        bean(ProjectDeletionService.class).request(project);
        bean(ProjectDeletionService.class).progress(project);
        assertEquals(0, jdbc().queryForObject("SELECT count(*) FROM metadata_analysis", Integer.class));
        assertTrue(bean(ProjectRepository.class).findById(project).isEmpty()); verifyNoInteractions(analyzer());
    }

    @Test void rejectsInvalidPathsBeforeEnqueueAndBlender() throws Exception {
        long project = project();
        for (String path : new String[]{"", "../a.blend", "/a.blend", "b/../a.blend", "missing.blend", "A.blend", "C:/a.blend", "b\\a.blend"}) {
            assertEquals("PROJECT_BLEND_SELECTION_INVALID", assertThrows(BusinessException.class,
                    () -> service().request(project, path, false)).getErrorCode().getCode());
        }
        assertEquals(0, jdbc().queryForObject("SELECT count(*) FROM metadata_analysis", Integer.class)); verifyNoInteractions(analyzer());
    }
}
