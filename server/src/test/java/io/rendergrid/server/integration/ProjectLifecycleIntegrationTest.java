package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.domain.project.service.ProjectAnalysisUseService;
import io.rendergrid.server.domain.project.service.ProjectService;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import io.rendergrid.server.domain.job.service.JobDeletionStorage;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.common.config.RenderGridProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import org.springframework.transaction.PlatformTransactionManager;
import io.rendergrid.server.domain.job.dto.CreateJobRequest;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.worker.service.WorkerService;
import io.rendergrid.server.domain.worker.dto.RegisterWorkerRequest;
import io.rendergrid.server.domain.worker.dto.HeartbeatRequest;
import io.rendergrid.server.common.exception.BusinessException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("postgres")
class ProjectLifecycleIntegrationTest {
    @Configuration(proxyBeanMethods = false)
    @Profile("project-lifecycle")
    static class StorageOverride {
        @Bean @Primary JobDeletionStorage projectLifecycleDeletionStorage(RenderGridProperties properties, OutputStorage outputStorage) {
            return spy(new JobDeletionStorage(properties, outputStorage));
        }
    }
    private static final String SCHEMA = "rg_projects_" + UUID.randomUUID().toString().replace("-", "");
    private static Path directory;
    private static ConfigurableApplicationContext context;

    static ConfigurableApplicationContext open() {
        return new SpringApplicationBuilder(ServerApplication.class, StorageOverride.class).profiles("project-lifecycle").web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("projects", Map.ofEntries(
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
    @BeforeAll static void start() throws Exception { directory = Files.createTempDirectory("project-lifecycle-"); context = open(); }
    @AfterAll static void stop() { try { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); } finally { context.close(); } }
    @BeforeEach void clear() {
        reset(bean(JobDeletionStorage.class));
        jdbc().execute("TRUNCATE project_analysis_use, project_deletion_file, job_deletion_file, render_output, task_attempt, task, job, project, worker CASCADE");
    }
    static JdbcTemplate jdbc() { return context.getBean(JdbcTemplate.class); }
    static <T> T bean(Class<T> type) { return context.getBean(type); }

    long project() throws IOException {
        String folder = UUID.randomUUID().toString();
        Files.createDirectories(directory.resolve("projects/" + folder + "/files"));
        Files.writeString(directory.resolve("projects/" + folder + "/archive.zip"), "fixture");
        Files.writeString(directory.resolve("projects/" + folder + "/files/scene.blend"), "fixture");
        return jdbc().queryForObject("INSERT INTO project(name, archive_path, created_at) VALUES ('fixture', ?, now()) RETURNING id", Long.class, folder + "/archive.zip");
    }
    Path archive(long project) { return directory.resolve("projects").resolve(jdbc().queryForObject("SELECT archive_path FROM project WHERE id = ?", String.class, project)); }
    long job(long project, String state) {
        return jdbc().queryForObject("""
                INSERT INTO job(project_id, blend_file_path, scene_name, start_frame, end_frame, status, created_at)
                VALUES (?, 'scene.blend', 'Scene', 1, 1, ?, now()) RETURNING id
                """, Long.class, project, state);
    }

    @Test void deletingLastJobKeepsProjectAndAllowsAnotherJobFromSameInput() throws Exception {
        long id = project(); Path archive = archive(id);
        bean(JobDeletionService.class).delete(job(id, "FAILED"));
        assertTrue(bean(ProjectRepository.class).existsById(id));
        assertTrue(Files.exists(archive));
        assertEquals(List.of("scene.blend"), bean(ProjectService.class).getProjectDetail(id).blendFiles());
        assertTrue(job(id, "PENDING") > 0);
    }

    @Test void deletionCancelsActiveJobAndPreservesFilesUntilCancellationConfirmation() throws Exception {
        long id = project(), other = project(); Path archive = archive(id), otherArchive = archive(other);
        long job = job(id, "PENDING"); job(id, "COMPLETED"); job(other, "COMPLETED");
        jdbc().update("INSERT INTO task(job_id, frame_number, status, execution_round, retry_count, created_at, updated_at) VALUES (?, 1, 'PENDING', 1, 0, now(), now())", job);
        var workers = bean(WorkerService.class);
        long worker = workers.register(new RegisterWorkerRequest("worker", 2, 1024L));
        workers.heartbeat(worker, new HeartbeatRequest(1, null, null, List.of()));
        var claim = bean(TaskAssignmentService.class).claim(worker).orElseThrow();
        var deletion = bean(ProjectDeletionService.class);
        assertTrue(deletion.request(id));
        Instant requested = bean(ProjectRepository.class).findById(id).orElseThrow().getDeletionRequestedAt();
        assertTrue(deletion.request(id));
        assertEquals(requested, bean(ProjectRepository.class).findById(id).orElseThrow().getDeletionRequestedAt());
        assertEquals("CANCELLING", jdbc().queryForObject("SELECT status FROM job WHERE id = ?", String.class, job));
        assertEquals("DELETING", bean(ProjectService.class).getProjectDetail(id).status());
        deletion.progress(id);
        assertTrue(Files.exists(archive));
        bean(TaskCancellationService.class).confirm(claim.attemptId(), worker);
        deletion.progress(id);
        assertFalse(bean(ProjectRepository.class).existsById(id));
        assertFalse(Files.exists(archive));
        assertTrue(Files.exists(otherArchive));
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM job", Long.class));
        assertFalse(deletion.request(id));
        assertThrows(BusinessException.class, () -> bean(TaskAssignmentService.class).start(claim.attemptId(), worker));
    }

    @Test void deletionBlocksManualRetryAndAnalysisAdmission() throws Exception {
        long id = project(), job = job(id, "FAILED");
        bean(ProjectDeletionService.class).request(id);
        assertEquals("PROJECT_DELETING", assertThrows(BusinessException.class,
                () -> bean(TaskFailureService.class).retry(job)).getErrorCode().getCode());
        assertEquals("PROJECT_DELETING", assertThrows(BusinessException.class,
                () -> bean(ProjectAnalysisUseService.class).open(id)).getErrorCode().getCode());
        assertEquals("PROJECT_DELETING", assertThrows(BusinessException.class,
                () -> bean(ProjectService.class).getProjectBlendFile(id, "scene.blend")).getErrorCode().getCode());
    }

    @Test void metadataReturningAfterProjectDeletionCannotCreateNewJob() throws Exception {
        long id = project();
        var analyzer = mock(BlenderMetadataAnalyzer.class);
        when(analyzer.analyze(id, "scene.blend")).thenAnswer(call -> {
            bean(ProjectDeletionService.class).request(id); bean(ProjectDeletionService.class).progress(id);
            return new SceneMetadataResponse(List.of(new SceneMetadataResponse.Scene("Scene", 1, 1)), List.of());
        });
        var service = new JobService(bean(JobRepository.class), bean(TaskRepository.class),
                analyzer, bean(PlatformTransactionManager.class), bean(ProjectRepository.class), context);
        assertEquals("PROJECT_NOT_FOUND", assertThrows(BusinessException.class,
                () -> service.createJob(new CreateJobRequest(id, "scene.blend", "Scene", 1, 1))).getErrorCode().getCode());
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job", Long.class));
    }

    @Test void fileFailureKeepsDurableDeletionAndRetriesAfterRestart() throws Exception {
        long id = project(); Path archive = archive(id);
        job(id, "COMPLETED");
        bean(ProjectDeletionService.class).request(id);
        // 허용 범위를 벗어난 경로의 정리 실패가 DB 상태를 되돌리거나 다른 파일을 지우지 않는지 확인한다.
        Path outside = Files.createDirectory(directory.resolve("outside-" + UUID.randomUUID()));
        jdbc().update("INSERT INTO project_deletion_file(project_id, storage_kind, relative_path) VALUES (?, 'PROJECT', ?)", id, "../" + outside.getFileName());
        assertThrows(IOException.class, () -> bean(ProjectDeletionService.class).progress(id));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job WHERE project_id = ?", Long.class, id));
        assertTrue(bean(ProjectRepository.class).findById(id).orElseThrow().isDeleting());
        context.close(); context = open();
        jdbc().update("DELETE FROM project_deletion_file WHERE project_id = ? AND relative_path LIKE '../%'", id);
        bean(ProjectDeletionService.class).progress(id);
        assertFalse(bean(ProjectRepository.class).existsById(id));
        assertFalse(Files.exists(archive));
        assertTrue(Files.exists(outside));
    }

    @Test void analysisIsInterruptedBeforeSourceFilesAreRemoved() throws Exception {
        long id = project(); Path archive = archive(id);
        CountDownLatch launched = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var running = executor.submit(() -> {
                try (var use = bean(ProjectAnalysisUseService.class).open(id)) {
                    Path java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
                    Process process = use.launch(new ProcessBuilder(java.toString(), "-cp",
                            Path.of(Sleeper.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(), Sleeper.class.getName()));
                    launched.countDown();
                    try { process.waitFor(); } catch (InterruptedException expected) { Thread.interrupted(); }
                }
                return true;
            });
            assertTrue(launched.await(10, TimeUnit.SECONDS));
            bean(ProjectDeletionService.class).request(id);
            assertTrue(Files.exists(archive));
            bean(ProjectDeletionService.class).progress(id);
            assertTrue(running.get(10, TimeUnit.SECONDS));
            bean(ProjectDeletionService.class).progress(id);
            assertFalse(Files.exists(archive));
            assertFalse(bean(ProjectRepository.class).existsById(id));
        }
    }

    @Test void unresolvedLaunchRecordAfterCrashNeverDeletesProjectFiles() throws Exception {
        long id = project(); Path archive = archive(id);
        jdbc().update("INSERT INTO project_analysis_use(id, project_id, owner_pid, owner_started_at, phase) VALUES (?, ?, ?, ?, 'LAUNCHING')",
                UUID.randomUUID(), id, Integer.MAX_VALUE, Timestamp.from(Instant.now().minusSeconds(60)));
        bean(ProjectDeletionService.class).request(id);
        bean(ProjectDeletionService.class).progress(id);
        assertTrue(Files.exists(archive));
        assertTrue(bean(ProjectRepository.class).findById(id).orElseThrow().isDeleting());
        assertEquals(1L, bean(ProjectAnalysisUseService.class).count(id));
    }

    @Test void fileCleanupDoesNotHoldProjectLockOrBlockDeletionStatusQueries() throws Exception {
        long id = project();
        Path archive = archive(id);
        CountDownLatch cleaning = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> {
            cleaning.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(bean(JobDeletionStorage.class)).delete(eq("PROJECT"), anyString());
        bean(ProjectDeletionService.class).request(id);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var cleanup = executor.submit(() -> { bean(ProjectDeletionService.class).progress(id); return true; });
            try {
                assertTrue(cleaning.await(5, TimeUnit.SECONDS));
                var status = executor.submit(() -> bean(ProjectService.class).getProjectDetail(id));
                assertEquals("DELETING", status.get(2, TimeUnit.SECONDS).status());
                assertTrue(executor.submit(() -> bean(ProjectDeletionService.class).request(id)).get(2, TimeUnit.SECONDS));
                assertTrue(Files.exists(archive));
            } finally { release.countDown(); }
            assertTrue(cleanup.get(10, TimeUnit.SECONDS));
        }
        assertFalse(Files.exists(archive));
    }

    @Test void creationWinningProjectLockIsIncludedInFollowingProjectDeletion() throws Exception {
        long id = project();
        CountDownLatch locked = new CountDownLatch(1), release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var created = executor.submit(() -> new TransactionTemplate(bean(PlatformTransactionManager.class)).execute(tx -> {
                bean(ProjectRepository.class).findByIdForUpdate(id).orElseThrow().requireActive();
                locked.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); } catch (InterruptedException failure) { throw new RuntimeException(failure); }
                long createdJob = job(id, "PENDING");
                jdbc().update("INSERT INTO task(job_id, frame_number, status, execution_round, retry_count, created_at, updated_at) VALUES (?, 1, 'PENDING', 1, 0, now(), now())", createdJob);
                return createdJob;
            }));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            var deletion = executor.submit(() -> bean(ProjectDeletionService.class).request(id));
            release.countDown();
            long job = created.get(10, TimeUnit.SECONDS);
            assertTrue(deletion.get(10, TimeUnit.SECONDS));
            assertEquals("CANCELLED", jdbc().queryForObject("SELECT status FROM job WHERE id = ?", String.class, job));
            bean(ProjectDeletionService.class).progress(id);
            assertFalse(bean(ProjectRepository.class).existsById(id));
            assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job WHERE project_id = ?", Long.class, id));
        }
    }

    @Test void cancellationBeforeAnalysisLaunchNeverStartsProcess() throws Exception {
        long id = project();
        CountDownLatch registered = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var analysis = executor.submit(() -> {
                try (var use = bean(ProjectAnalysisUseService.class).open(id)) {
                    registered.countDown();
                    try { Thread.sleep(60000); } catch (InterruptedException expected) { Thread.interrupted(); }
                    assertEquals("PROJECT_DELETING", assertThrows(BusinessException.class,
                            () -> use.launch(new ProcessBuilder("must-not-start"))).getErrorCode().getCode());
                }
                return true;
            });
            assertTrue(registered.await(5, TimeUnit.SECONDS));
            bean(ProjectDeletionService.class).request(id);
            bean(ProjectDeletionService.class).progress(id);
            assertTrue(analysis.get(10, TimeUnit.SECONDS));
            bean(ProjectDeletionService.class).progress(id);
            assertFalse(bean(ProjectRepository.class).existsById(id));
        }
    }

    private Process sleeper() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        return new ProcessBuilder(java.toString(), "-cp", Path.of(Sleeper.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(), Sleeper.class.getName()).start();
    }

    private void orphan(long project, String phase, Process process, Instant start) {
        jdbc().update("""
                INSERT INTO project_analysis_use(id, project_id, owner_pid, owner_started_at, phase, process_pid, process_started_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), project, Integer.MAX_VALUE, Timestamp.from(Instant.now().minusSeconds(60)), phase,
                process == null ? null : process.pid(), start == null ? null : Timestamp.from(start));
    }

    @Test void knownOrphanAnalysisIsStoppedBeforeSourceDeletion() throws Exception {
        long id = project(); Path archive = archive(id);
        Process process = sleeper();
        try {
            orphan(id, "RUNNING", process, process.info().startInstant().orElseThrow());
            bean(ProjectDeletionService.class).request(id);
            bean(ProjectDeletionService.class).progress(id);
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            bean(ProjectDeletionService.class).progress(id);
            assertFalse(Files.exists(archive));
            assertFalse(bean(ProjectRepository.class).existsById(id));
        } finally { if (process.isAlive()) { process.destroyForcibly(); process.waitFor(); } }
    }

    @Test void differentProcessStartTimeNeverKillsReusedPid() throws Exception {
        long id = project(); Path archive = archive(id);
        Process process = sleeper();
        try {
            orphan(id, "RUNNING", process, process.info().startInstant().orElseThrow().minusSeconds(1));
            bean(ProjectDeletionService.class).request(id);
            bean(ProjectDeletionService.class).progress(id);
            assertTrue(process.isAlive());
            assertTrue(Files.exists(archive));
            assertEquals(1, bean(ProjectAnalysisUseService.class).count(id));
        } finally { process.destroyForcibly(); process.waitFor(); }
    }

    @Test void orphanPreparingRecordWithoutLaunchCanBeReleasedAfterOwnerExit() throws Exception {
        long id = project(); Path archive = archive(id);
        orphan(id, "PREPARING", null, null);
        bean(ProjectDeletionService.class).request(id);
        bean(ProjectDeletionService.class).progress(id);
        assertFalse(Files.exists(archive));
        assertFalse(bean(ProjectRepository.class).existsById(id));
    }

    public static class Sleeper { public static void main(String[] args) throws Exception { Thread.sleep(60000); } }
}
