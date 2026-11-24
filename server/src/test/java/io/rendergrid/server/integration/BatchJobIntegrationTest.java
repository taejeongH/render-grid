package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.dto.BatchCreateJobRequest;
import io.rendergrid.server.domain.job.dto.BatchCreateJobRequest.SceneRequest;
import io.rendergrid.server.domain.job.dto.BatchCreatedJobsResponse;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.repository.MetadataAnalysisRepository;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.domain.task.service.SchedulingRequested;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("postgres")
class BatchJobIntegrationTest {
    @Configuration(proxyBeanMethods = false) @Profile("batch-job-test")
    static class TestConfiguration {
        @Bean @Primary BlenderMetadataAnalyzer testBatchAnalyzer() { return mock(BlenderMetadataAnalyzer.class); }
        @Bean EventProbe batchEventProbe() { return new EventProbe(); }
    }
    static class EventProbe {
        final List<SchedulingRequested> events = new CopyOnWriteArrayList<>();
        @TransactionalEventListener public void afterCommit(SchedulingRequested event) { events.add(event); }
    }
    private static final String SCHEMA = "rg_batch_" + UUID.randomUUID().toString().replace("-", "");
    private static ConfigurableApplicationContext context;
    private static Path directory;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long LOCK = 670001;

    @BeforeAll static void start() throws Exception {
        directory = Files.createTempDirectory("batch-jobs-");
        context = new SpringApplicationBuilder(ServerApplication.class, TestConfiguration.class).profiles("batch-job-test")
                .web(WebApplicationType.NONE).initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("batch", Map.ofEntries(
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
    @AfterAll static void stop() { try { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); } finally { context.close(); } }
    @BeforeEach void clear() {
        jdbc().execute("TRUNCATE metadata_analysis, project_analysis_use, project_deletion_file, job_deletion_file, render_output, task_attempt, task, job, project, worker CASCADE");
        bean(EventProbe.class).events.clear(); reset(bean(BlenderMetadataAnalyzer.class));
    }
    static <T> T bean(Class<T> type) { return context.getBean(type); }
    static JdbcTemplate jdbc() { return bean(JdbcTemplate.class); }
    static JobService service() { return bean(JobService.class); }
    long project() throws Exception {
        String folder = UUID.randomUUID().toString();
        Path files = Files.createDirectories(directory.resolve("projects/" + folder + "/files"));
        Files.writeString(files.resolve("main.blend"), "fixture"); Files.writeString(files.getParent().resolve("archive.zip"), "fixture");
        long project = bean(ProjectRepository.class).saveAndFlush(new Project("fixture", folder + "/archive.zip", Instant.now())).getId();
        var metadata = new SceneMetadataResponse(IntStream.range(0, 12).mapToObj(i -> new SceneMetadataResponse.Scene("S" + i, 1, 3)).toList(), List.of());
        jdbc().update("INSERT INTO metadata_analysis(project_id, blend_file, status, requested_at, result_json, result_version) VALUES (?, 'main.blend', 'READY', now(), ?, 'fixture')", project, JSON.writeValueAsString(metadata));
        return project;
    }
    BatchCreateJobRequest request(long project, SceneRequest... scenes) { return new BatchCreateJobRequest(project, "main.blend", List.of(scenes)); }
    SceneRequest scene(int id, int start, int end) { return new SceneRequest("S" + id, start, end); }
    long count(String table) { return jdbc().queryForObject("SELECT count(*) FROM " + table, Long.class); }

    @Test void createsTenScenesInInputOrderAndConcurrentResubmissionCreatesNewJobs() throws Exception {
        long project = project();
        var input = request(project, IntStream.range(0, 10).mapToObj(i -> scene(9 - i, 1, 1)).toArray(SceneRequest[]::new));
        BatchCreatedJobsResponse first = service().createJobs(input);
        assertEquals(IntStream.range(0, 10).mapToObj(i -> "S" + (9 - i)).toList(), first.jobs().stream().map(job -> job.sceneName()).toList());
        assertEquals(10, first.totalTasks()); assertEquals(1, bean(EventProbe.class).events.size());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> service().createJobs(input)); var b = executor.submit(() -> service().createJobs(input));
            var aa = a.get(10, TimeUnit.SECONDS); var bb = b.get(10, TimeUnit.SECONDS);
            assertTrue(aa.jobs().stream().noneMatch(x -> bb.jobs().stream().anyMatch(y -> y.jobId() == x.jobId())));
        }
        assertEquals(30, count("job")); assertEquals(30, count("task")); assertEquals(3, bean(EventProbe.class).events.size());
        verifyNoInteractions(bean(BlenderMetadataAnalyzer.class));
    }

    @Test void rejectsLaterUnknownSceneDuplicatesAndElevenScenesWithoutPartialRows() throws Exception {
        long project = project();
        for (var input : List.of(request(project, scene(0, 1, 1), new SceneRequest("Missing", 1, 1)),
                request(project, scene(0, 1, 1), scene(0, 2, 2)),
                request(project, IntStream.range(0, 11).mapToObj(i -> scene(i, 1, 1)).toArray(SceneRequest[]::new)))) {
            assertThrows(BusinessException.class, () -> service().createJobs(input));
            assertEquals(0, count("job")); assertEquals(0, count("task")); assertEquals(0, bean(EventProbe.class).events.size());
        }
    }

    @Test void acceptsTotal10000AndRejects10001AndPreservesPerJobRange() throws Exception {
        long project = project();
        var result = service().createJobs(request(project, scene(0, 1, 5000), scene(1, 1, 5000)));
        assertEquals(10000, result.totalTasks()); assertEquals(10000, count("task"));
        var failure = assertThrows(BusinessException.class, () -> service().createJobs(request(project, scene(0, 1, 5000), scene(1, 1, 5001))));
        assertEquals("JOB_BATCH_TASK_LIMIT_EXCEEDED", failure.getErrorCode().getCode());
        assertEquals(2, count("job")); assertEquals(10000, count("task"));
        assertEquals("JOB_FRAME_RANGE_INVALID", assertThrows(BusinessException.class, () -> service().createJobs(request(project, scene(0, 1, 10001)))).getErrorCode().getCode());
        assertEquals("JOB_FRAME_RANGE_INVALID", assertThrows(BusinessException.class, () -> service().createJobs(request(project, scene(0, -1048575, -1048575)))).getErrorCode().getCode());
        assertEquals(2, service().createJobs(request(project, scene(0, -1048574, -1048574), scene(1, 1048574, 1048574))).totalTasks());
    }

    @Test void laterDatabaseInsertFailureRollsBackWholeBatch() throws Exception { assertDatabaseFailure(false); }
    @Test void deferredCommitFailureRollsBackWholeBatchAndNeverDeliversCommitEvent() throws Exception { assertDatabaseFailure(true); }
    private void assertDatabaseFailure(boolean deferred) throws Exception {
        long project = project();
        jdbc().execute("""
                CREATE FUNCTION reject_batch_task() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN
                    IF NEW.frame_number = 42 THEN RAISE EXCEPTION '뒤쪽 Scene Task 저장 실패 주입'; END IF;
                    RETURN NEW;
                END $$
                """);
        jdbc().execute(deferred ? "CREATE CONSTRAINT TRIGGER reject_batch_task AFTER INSERT ON task DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_batch_task()"
                : "CREATE TRIGGER reject_batch_task BEFORE INSERT ON task FOR EACH ROW EXECUTE FUNCTION reject_batch_task()");
        try {
            assertThrows(RuntimeException.class, () -> service().createJobs(request(project, scene(0, 1, 2), scene(1, 42, 42))));
            assertEquals(0, count("job")); assertEquals(0, count("task")); assertEquals(0, bean(EventProbe.class).events.size());
            assertEquals(1, count("metadata_analysis")); assertEquals(1, count("project"));
        } finally { jdbc().execute("DROP TRIGGER reject_batch_task ON task"); jdbc().execute("DROP FUNCTION reject_batch_task()"); }
    }

    @Test void missingInitialMetadataRejectsButRefreshWithOldSuccessAllowsAllScenes() throws Exception {
        long project = project();
        jdbc().update("UPDATE metadata_analysis SET status = 'ANALYZING', use_id = ?", UUID.randomUUID());
        assertEquals(2, service().createJobs(request(project, scene(0, 1, 1), scene(1, 1, 1))).jobs().size());
        jdbc().update("UPDATE metadata_analysis SET result_json = NULL");
        assertEquals("METADATA_NOT_READY", assertThrows(BusinessException.class, () -> service().createJobs(request(project, scene(0, 1, 1)))).getErrorCode().getCode());
        assertEquals(2, count("job"));
    }

    @Test void resultRefreshWaitsUntilWholeBatchSnapshotHasBeenUsed() throws Exception {
        long project = project(); UUID use = UUID.randomUUID();
        jdbc().update("UPDATE metadata_analysis SET status = 'ANALYZING', use_id = ? WHERE project_id = ?", use, project);
        long analysis = jdbc().queryForObject("SELECT id FROM metadata_analysis WHERE project_id = ?", Long.class, project);
        installPause();
        try (Connection lock = bean(DataSource.class).getConnection(); var executor = Executors.newFixedThreadPool(2)) {
            lock.createStatement().execute("SELECT pg_advisory_lock(" + LOCK + ")");
            var creation = executor.submit(() -> service().createJobs(request(project, scene(0, 1, 1), scene(1, 1, 1))));
            try {
            awaitPausedInsert();
            var trying = new CountDownLatch(1); var changed = new CountDownLatch(1);
            var refresh = executor.submit(() -> {
                trying.countDown(); new TransactionTemplate(bean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
                    bean(ProjectRepository.class).findByIdForUpdate(project).orElseThrow();
                    bean(MetadataAnalysisRepository.class).complete(analysis, use, JSON.writeValueAsString(new SceneMetadataResponse(List.of(new SceneMetadataResponse.Scene("New", 1, 1)), List.of())), "new", Instant.now()); changed.countDown();
                });
            });
            assertTrue(trying.await(5, TimeUnit.SECONDS)); awaitProjectLock(); assertEquals(1, changed.getCount());
            lock.createStatement().execute("SELECT pg_advisory_unlock(" + LOCK + ")");
            assertEquals(List.of("S0", "S1"), creation.get(10, TimeUnit.SECONDS).jobs().stream().map(job -> job.sceneName()).toList());
            refresh.get(10, TimeUnit.SECONDS);
            assertEquals("New", bean(MetadataAnalysisService.class).getScenes(project, "main.blend").scenes().getFirst().name());
            } finally { lock.createStatement().execute("SELECT pg_advisory_unlock(" + LOCK + ")"); }
        } finally { removePause(); }
    }

    @Test void creationAndDeletionSerializeAndDeletionWinnerRejectsWholeRequest() throws Exception {
        long project = project(); installPause();
        try (Connection lock = bean(DataSource.class).getConnection(); var executor = Executors.newFixedThreadPool(2)) {
            lock.createStatement().execute("SELECT pg_advisory_lock(" + LOCK + ")");
            var creation = executor.submit(() -> service().createJobs(request(project, scene(0, 1, 1), scene(1, 1, 1))));
            try {
            awaitPausedInsert(); var trying = new CountDownLatch(1); var deleted = new CountDownLatch(1);
            var deletion = executor.submit(() -> { trying.countDown(); bean(ProjectDeletionService.class).request(project); deleted.countDown(); });
            assertTrue(trying.await(5, TimeUnit.SECONDS)); awaitProjectLock(); assertEquals(1, deleted.getCount());
            lock.createStatement().execute("SELECT pg_advisory_unlock(" + LOCK + ")");
            assertEquals(2, creation.get(10, TimeUnit.SECONDS).jobs().size()); deletion.get(10, TimeUnit.SECONDS);
            assertEquals(2, jdbc().queryForObject("SELECT count(*) FROM job WHERE status = 'CANCELLED'", Integer.class));
            assertEquals("PROJECT_DELETING", assertThrows(BusinessException.class, () -> service().createJobs(request(project, scene(2, 1, 1)))).getErrorCode().getCode());
            assertEquals(2, count("job"));
            } finally { lock.createStatement().execute("SELECT pg_advisory_unlock(" + LOCK + ")"); }
        } finally { removePause(); }
    }

    private void installPause() {
        jdbc().execute("CREATE FUNCTION pause_batch_job() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_advisory_xact_lock(" + LOCK + "); RETURN NEW; END $$");
        jdbc().execute("CREATE TRIGGER pause_batch_job BEFORE INSERT ON job FOR EACH ROW EXECUTE FUNCTION pause_batch_job()");
    }
    private void removePause() { jdbc().execute("DROP TRIGGER pause_batch_job ON job"); jdbc().execute("DROP FUNCTION pause_batch_job()"); }
    private void awaitProjectLock() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (jdbc().queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE ? AND cardinality(pg_blocking_pids(pid)) > 0",
                Integer.class, "%" + SCHEMA + ".project%") == 0) {
            if (System.nanoTime() > deadline) fail("다른 요청의 실제 Project Lock 대기를 확인하지 못했습니다.");
            Thread.sleep(10);
        }
    }

    private void awaitPausedInsert() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (jdbc().queryForObject("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND classid = 0 AND objid = 670001 AND NOT granted", Integer.class) == 0) {
            if (System.nanoTime() > deadline) fail("Job INSERT 대기 지점에 도달하지 않았습니다."); Thread.sleep(10);
        }
    }
    @Test void persistsScenePrefixesAndRejectsInvalidLaterPrefixAtomically() throws Exception {
        long project = project();
        var result = service().createJobs(request(project, new SceneRequest("S0", 1, 1, "Same"), new SceneRequest("S1", 1, 1, "Same")));
        assertEquals(2, jdbc().queryForObject("SELECT count(*) FROM job WHERE output_prefix = 'Same'", Integer.class));
        assertNotEquals(result.jobs().get(0).jobId(), result.jobs().get(1).jobId());
        assertThrows(BusinessException.class, () -> service().createJobs(request(project, new SceneRequest("S2", 1, 1, "Valid"), new SceneRequest("S3", 1, 1, "NUL"))));
        assertEquals(2, count("job")); assertEquals(2, count("task"));
        service().createJobs(request(project, new SceneRequest("S2", 1, 1, null), new SceneRequest("S3", 1, 1, "")));
        assertEquals(2, jdbc().queryForObject("SELECT count(*) FROM job WHERE output_prefix IS NULL", Integer.class));
    }

    @Test void persistsDifferentScenePrefixesInInputOrder() throws Exception {
        long project = project();
        var result = service().createJobs(request(project, new SceneRequest("S0", 1, 1, "Heavy"), new SceneRequest("S1", 1, 1, "Light")));
        assertEquals(List.of("Heavy", "Light"), result.jobs().stream().map(job ->
                jdbc().queryForObject("SELECT output_prefix FROM job WHERE id = ?", String.class, job.jobId())).toList());
    }

}
