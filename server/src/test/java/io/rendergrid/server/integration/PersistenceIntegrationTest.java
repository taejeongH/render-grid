package io.rendergrid.server.integration;

import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectService;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.worker.entity.Worker;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import io.rendergrid.server.ServerApplication;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.io.ByteArrayOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.mock.web.MockMultipartFile;

import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.job.dto.CreateJobRequest;
import io.rendergrid.server.domain.job.dto.JobResponse;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.task.dto.TaskResponse;
import io.rendergrid.server.domain.task.service.TaskService;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.IllegalTransactionStateException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class PersistenceIntegrationTest {
    private static final String SCHEMA = "rg_test_" + UUID.randomUUID().toString().replace("-", "");
    private static final Instant NOW = Instant.parse("2026-11-01T01:02:03Z");
    private static ConfigurableApplicationContext context;
    private static Path storage;

    @BeforeAll
    static void start() throws Exception {
        storage = Files.createTempDirectory("rendergrid-persistence-");
        context = openContext();
    }

    private static ConfigurableApplicationContext openContext() {
        return new SpringApplicationBuilder(ServerApplication.class)
                .web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("integration", Map.ofEntries(
                                Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")),
                                Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                                Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                                Map.entry("spring.datasource.hikari.schema", SCHEMA),
                                Map.entry("spring.flyway.default-schema", SCHEMA),
                                Map.entry("spring.jpa.properties.hibernate.default_schema", SCHEMA),
                                Map.entry("rendergrid.projects-directory", storage.resolve("projects").toString()),
                                Map.entry("rendergrid.outputs-directory", storage.resolve("outputs").toString()),
                                Map.entry("rendergrid.analysis-directory", storage.resolve("analysis").toString())
                        ))))
                .run();
    }

    @AfterAll
    static void stop() {
        if (context != null) {
            try {
                // 테스트가 생성한 임의 이름의 스키마만 정리한다.
                context.getBean(JdbcTemplate.class).execute("DROP SCHEMA " + SCHEMA + " CASCADE");
            } finally {
                context.close();
            }
        }
    }

    private static <T> T transaction(Function<EntityManager, T> work) {
        return new TransactionTemplate(context.getBean(PlatformTransactionManager.class))
                .execute(status -> work.apply(EntityManagerFactoryUtils.getTransactionalEntityManager(context.getBean(EntityManagerFactory.class))));
    }

    private static <T> T repository(Class<T> type) { return context.getBean(type); }

    private record Fixture(Project project, Job job, Worker worker, Task task, TaskAttempt attempt) {}

    private static Fixture fixture() {
        Project project = repository(ProjectRepository.class).saveAndFlush(new Project("sample", "project.zip", NOW));
        Job job = repository(JobRepository.class).saveAndFlush(new Job(project.getId(), "scene.blend", "Scene",
                1, 2, JobStatus.PENDING, NOW, null, null));
        Worker worker = repository(WorkerRepository.class).saveAndFlush(new Worker("worker", "TEST_ONLY",
                null, null, null, NOW));
        Task task = repository(TaskRepository.class).saveAndFlush(new Task(job.getId(), 1, TaskStatus.PENDING,
                1, 0, null, NOW, NOW));
        TaskAttempt attempt = repository(TaskAttemptRepository.class).saveAndFlush(new TaskAttempt(task.getId(),
                worker.getId(), 1, 1, AttemptStatus.ASSIGNED, NOW.plusSeconds(60), NOW,
                null, null, null, null));
        return new Fixture(project, job, worker, task, attempt);
    }

    private static RenderOutput output(Fixture f, Long attemptId) {
        return new RenderOutput(f.task.getId(), attemptId, "output.exr", "EXR", 4096L, NOW);
    }

    private static JobService jobCreationService(TaskRepository taskRepository) throws Exception {
        var analyzer = mock(BlenderMetadataAnalyzer.class);
        when(analyzer.analyze(anyLong(), eq("scene.blend")))
                .thenReturn(new SceneMetadataResponse(List.of(
                        new SceneMetadataResponse.Scene("Scene", 1, 120)), List.of()));
        return new JobService(repository(JobRepository.class), taskRepository,
                analyzer, context.getBean(PlatformTransactionManager.class));
    }

    @Test
    void createsJobsAtomicallyAndReadsPagedTasksAndCounts() throws Exception {
        Project project = repository(ProjectRepository.class).saveAndFlush(new Project("job-project", "job.zip", NOW));
        var service = jobCreationService(repository(TaskRepository.class));
        var request = new CreateJobRequest(project.getId(), "scene.blend", "Scene", -2, 2);
        var first = service.createJob(request);
        var second = service.createJob(request);
        assertNotEquals(first.jobId(), second.jobId());
        var queryService = context.getBean(JobService.class);
        var detail = queryService.getJob(first.jobId());
        assertEquals(5, detail.totalTasks());
        assertEquals(5, detail.pendingTasks());
        assertEquals(0.0, detail.progressPercent());
        assertEquals(project.getId(), detail.projectId());
        assertEquals("scene.blend", detail.blendFile());
        var taskService = context.getBean(TaskService.class);
        var tasks = taskService.getTasks(first.jobId(), PageRequest.of(1, 2));
        assertEquals(List.of(0, 1), tasks.items().stream().map(TaskResponse::frameNumber).toList());
        assertEquals(5, tasks.totalElements());
        assertEquals(3, tasks.totalPages());
        assertTrue(taskService.getTasks(first.jobId(), PageRequest.of(9, 2)).items().isEmpty());
        var jobs = queryService.getJobs(PageRequest.of(0, 100));
        var jobIds = jobs.items().stream().map(JobResponse::id).toList();
        assertTrue(jobIds.indexOf(second.jobId()) < jobIds.indexOf(first.jobId()));
        assertEquals(5, jobs.items().stream().filter(job -> job.id() == first.jobId()).findFirst().orElseThrow().pendingTasks());
    }

    @Test
    void rollsBackPersistedJobWhenTaskCreationFails() throws Exception {
        Project project = repository(ProjectRepository.class).saveAndFlush(new Project("rollback", "rollback.zip", NOW));
        long countBefore = repository(JobRepository.class).count();
        var taskRepository = mock(TaskRepository.class);
        when(taskRepository.saveAll(any()))
                .thenThrow(new IllegalStateException("Task 저장 실패 테스트"));
        var service = jobCreationService(taskRepository);
        assertThrows(IllegalStateException.class, () -> service.createJob(new CreateJobRequest(
                project.getId(), "scene.blend", "Scene", 1, 2)));
        assertEquals(countBefore, repository(JobRepository.class).count());
    }

    @Test
    void serializesConcurrentTaskChangesAndAggregatesJobWithinSameTransaction() throws Exception {
        Project project = repository(ProjectRepository.class).saveAndFlush(new Project("concurrent", "concurrent.zip", NOW));
        long jobId = jobCreationService(repository(TaskRepository.class)).createJob(
                new CreateJobRequest(project.getId(), "scene.blend", "Scene", 1, 2)).jobId();
        var service = context.getBean(JobService.class);
        var sql = context.getBean(JdbcTemplate.class);
        transaction(em -> {
            repository(JobRepository.class).findByIdForUpdate(jobId).orElseThrow();
            sql.update("UPDATE task SET status = 'RUNNING' WHERE job_id = ?", jobId);
            service.aggregateJobStatus(jobId);
            return null;
        });
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var futures = new ArrayList<Future<?>>();
            for (int frame = 1; frame <= 2; frame++) {
                int targetFrame = frame;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("동시 실행 대기 시간 초과");
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("동시 실행 대기가 중단되었습니다.", failure);
                    }
                    transaction(em -> {
                        repository(JobRepository.class).findByIdForUpdate(jobId).orElseThrow();
                        sql.update("UPDATE task SET status = 'FAILED' WHERE job_id = ? AND frame_number = ?", jobId, targetFrame);
                        service.aggregateJobStatus(jobId);
                        return null;
                    });
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (var future : futures) future.get(20, TimeUnit.SECONDS);
        }
        var result = service.getJob(jobId);
        assertEquals(JobStatus.FAILED, result.status());
        assertEquals(2, result.failedTasks());
        assertNotNull(result.startedAt());
        assertNotNull(result.finishedAt());
        transaction(em -> {
            service.aggregateJobStatus(jobId);
            return null;
        });
        assertEquals(result.finishedAt(), service.getJob(jobId).finishedAt());
        assertThrows(IllegalTransactionStateException.class, () -> service.aggregateJobStatus(jobId));
    }

    @Test
    void savesAndReadsAllEntitiesWithLongIdsAndNullableFields() {
        transaction(em -> {
            Fixture f = fixture();
            f.task.referenceAttempt(f.attempt);
            RenderOutput result = repository(RenderOutputRepository.class).saveAndFlush(output(f, f.attempt.getId()));
            em.flush();
            em.clear();
            assertEquals("project.zip", repository(ProjectRepository.class).findById(f.project.getId()).orElseThrow().getArchivePath());
            Job job = repository(JobRepository.class).findById(f.job.getId()).orElseThrow();
            assertEquals("scene.blend", job.getBlendFilePath());
            assertNull(job.getStartedAt());
            assertEquals(NOW, job.getCreatedAt());
            assertEquals(f.attempt.getId(), repository(TaskRepository.class).findById(f.task.getId()).orElseThrow().getCurrentAttemptId());
            TaskAttempt attempt = repository(TaskAttemptRepository.class).findById(f.attempt.getId()).orElseThrow();
            assertEquals(AttemptStatus.ASSIGNED, attempt.getStatus());
            assertNull(attempt.getFinishedAt());
            Worker worker = repository(WorkerRepository.class).findById(f.worker.getId()).orElseThrow();
            assertEquals("TEST_ONLY", worker.getStatus());
            assertNull(worker.getCpuCores());
            assertEquals(4096L, repository(RenderOutputRepository.class).findById(result.getId()).orElseThrow().getFileSize());
            assertTrue(result.getId() > 0);
            return null;
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"task-frame", "attempt-number", "output-task", "current-attempt", "output-attempt",
            "task-round", "task-retry", "attempt-round", "attempt-sequence", "task-status", "attempt-status", "job-status",
            "missing-project", "missing-worker", "missing-task"})
    void databaseRejectsInvalidReferencesDuplicatesAndValues(String scenario) {
        // DB 자체의 제약을 검증하기 위해 일부 요청은 JPA 검증을 우회하는 SQL로 실행한다.
        assertThrows(DataIntegrityViolationException.class, () -> transaction(em -> {
            Fixture f = fixture();
            JdbcTemplate sql = context.getBean(JdbcTemplate.class);
            switch (scenario) {
                case "task-frame" -> repository(TaskRepository.class).saveAndFlush(new Task(f.job.getId(), 1,
                        TaskStatus.PENDING, 1, 0, null, NOW, NOW));
                case "attempt-number" -> repository(TaskAttemptRepository.class).saveAndFlush(new TaskAttempt(
                        f.task.getId(), f.worker.getId(), 1, 1, AttemptStatus.ASSIGNED, NOW.plusSeconds(60), NOW,
                        null, null, null, null));
                case "output-task" -> {
                    repository(RenderOutputRepository.class).saveAndFlush(output(f, f.attempt.getId()));
                    repository(RenderOutputRepository.class).saveAndFlush(output(f, f.attempt.getId()));
                }
                case "current-attempt", "output-attempt" -> {
                    Fixture other = fixture();
                    if (scenario.equals("current-attempt")) {
                        sql.update("UPDATE task SET current_attempt_id = ? WHERE id = ?", other.attempt.getId(), f.task.getId());
                    } else {
                        repository(RenderOutputRepository.class).saveAndFlush(output(f, other.attempt.getId()));
                    }
                }
                case "task-round" -> sql.update("UPDATE task SET execution_round = 0 WHERE id = ?", f.task.getId());
                case "task-retry" -> sql.update("UPDATE task SET retry_count = -1 WHERE id = ?", f.task.getId());
                case "attempt-round" -> sql.update("UPDATE task_attempt SET execution_round = 0 WHERE id = ?", f.attempt.getId());
                case "attempt-sequence" -> sql.update("UPDATE task_attempt SET attempt_number = 0 WHERE id = ?", f.attempt.getId());
                case "task-status" -> sql.update("UPDATE task SET status = 'UNKNOWN' WHERE id = ?", f.task.getId());
                case "attempt-status" -> sql.update("UPDATE task_attempt SET status = 'UNKNOWN' WHERE id = ?", f.attempt.getId());
                case "job-status" -> sql.update("UPDATE job SET status = 'UNKNOWN' WHERE id = ?", f.job.getId());
                case "missing-project" -> sql.update("UPDATE job SET project_id = -1 WHERE id = ?", f.job.getId());
                case "missing-worker" -> sql.update("UPDATE task_attempt SET worker_id = -1 WHERE id = ?", f.attempt.getId());
                case "missing-task" -> sql.update("UPDATE task_attempt SET task_id = -1 WHERE id = ?", f.attempt.getId());
                default -> throw new IllegalArgumentException("정의되지 않은 테스트 시나리오입니다: " + scenario);
            }
            return null;
        }));
    }

    @Test
    void doesNotCascadeDeleteReferencedProject() {
        assertThrows(DataIntegrityViolationException.class, () -> transaction(em -> {
            Fixture f = fixture();
            repository(ProjectRepository.class).deleteById(f.project.getId());
            repository(ProjectRepository.class).flush();
            return null;
        }));
    }

    @Test
    void preservesCommittedDataAcrossApplicationRestartAndMigrationRerun() {
        Long[] ids = transaction(em -> {
            Fixture f = fixture();
            f.task.referenceAttempt(f.attempt);
            RenderOutput result = repository(RenderOutputRepository.class).saveAndFlush(output(f, f.attempt.getId()));
            em.flush();
            return new Long[]{f.project.getId(), f.job.getId(), f.worker.getId(), f.task.getId(),
                    f.attempt.getId(), result.getId()};
        });
        context.close();
        context = openContext();
        assertEquals("sample", repository(ProjectRepository.class).findById(ids[0]).orElseThrow().getName());
        assertEquals("scene.blend", repository(JobRepository.class).findById(ids[1]).orElseThrow().getBlendFilePath());
        assertEquals("TEST_ONLY", repository(WorkerRepository.class).findById(ids[2]).orElseThrow().getStatus());
        assertEquals(ids[4], repository(TaskRepository.class).findById(ids[3]).orElseThrow().getCurrentAttemptId());
        assertEquals(AttemptStatus.ASSIGNED, repository(TaskAttemptRepository.class).findById(ids[4]).orElseThrow().getStatus());
        assertEquals("output.exr", repository(RenderOutputRepository.class).findById(ids[5]).orElseThrow().getStoragePath());
        assertEquals(1, context.getBean(JdbcTemplate.class)
                .queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success", Integer.class));
    }

    @Test
    void retainsUploadedProjectAndReusesItForMultipleJobsAcrossRestart() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("scene/main.blend"));
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
        }
        var service = context.getBean(ProjectService.class);
        var project = service.uploadProject(new MockMultipartFile("file", "sample.zip", "application/zip", bytes.toByteArray()));
        Job first = repository(JobRepository.class).saveAndFlush(new Job(project.id(), "scene/main.blend", "Scene",
                1, 2, JobStatus.PENDING, NOW, null, null));
        Job second = repository(JobRepository.class).saveAndFlush(new Job(project.id(), "scene/main.blend", "Scene",
                3, 4, JobStatus.PENDING, NOW, null, null));
        Path originalArchive = service.getProjectArchive(project.id()).archivePath();
        context.close();
        context = openContext();
        service = context.getBean(ProjectService.class);
        assertEquals(List.of("scene/main.blend"), service.getProjectDetail(project.id()).blendFiles());
        assertArrayEquals(bytes.toByteArray(), Files.readAllBytes(service.getProjectArchive(project.id()).archivePath()));
        assertEquals(project.id(), repository(JobRepository.class).findById(first.getId()).orElseThrow().getProjectId());
        assertEquals(project.id(), repository(JobRepository.class).findById(second.getId()).orElseThrow().getProjectId());
        assertEquals(originalArchive, service.getProjectArchive(project.id()).archivePath());
    }
}
