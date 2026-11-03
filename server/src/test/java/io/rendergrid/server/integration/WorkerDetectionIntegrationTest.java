package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.job.entity.*;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.entity.*;
import io.rendergrid.server.domain.task.repository.*;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.worker.entity.*;
import io.rendergrid.server.domain.worker.dto.*;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import io.rendergrid.server.domain.worker.service.*;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Tag("postgres")
class WorkerDetectionIntegrationTest {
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
        return openContext(false);
    }

    private static ConfigurableApplicationContext openContext(boolean scheduled) {
        return new SpringApplicationBuilder(ServerApplication.class)
                .web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("integration", Map.ofEntries(
                                Map.entry("rendergrid.worker.api-token", "integration-token"),
                                Map.entry("rendergrid.worker.detection-enabled", Boolean.toString(scheduled)),
                                Map.entry("rendergrid.worker.detection-delay", "20ms"),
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

    @BeforeEach
    void clearFixtures() {
        context.getBean(JdbcTemplate.class).execute("TRUNCATE render_output, task_attempt, task, job, project, worker CASCADE");
    }

    private static Job pendingJob(int... frames) {
        return transaction(em -> {
            Project project = repository(ProjectRepository.class).save(new Project("sample", "sample/archive.zip", NOW));
            Job job = repository(JobRepository.class).save(new Job(project.getId(), "scene.blend", "Scene", -10, 100,
                    JobStatus.PENDING, NOW, null, null));
            for (int frame : frames) {
                repository(TaskRepository.class).save(new Task(job.getId(), frame, TaskStatus.PENDING, 1, 0, null, NOW, NOW));
            }
            return job;
        });
    }

    private static long readyWorker() {
        WorkerService workerService = repository(WorkerService.class);
        long workerId = workerService.register(new RegisterWorkerRequest("worker", 4, 1000L));
        workerService.heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        return workerId;
    }

    private WorkerDetectionService detector(Instant now, int batchSize) {
        return new WorkerDetectionService(repository(WorkerRepository.class), repository(TaskAttemptRepository.class),
                repository(TaskRepository.class), repository(JobRepository.class),
                new WorkerProperties("test-token", Duration.ofSeconds(60), Duration.ofSeconds(60),
                        Duration.ofSeconds(5), batchSize), Clock.fixed(now, ZoneOffset.UTC),
                repository(PlatformTransactionManager.class));
    }

    @Test
    void schedulerAutomaticallyDetectsUnresponsiveRegistrationWithoutReadSideEffects() {
        context.close();
        context = openContext(true);
        try {
            long workerId = repository(WorkerService.class).register(new RegisterWorkerRequest("unresponsive", null, null));
            repository(JdbcTemplate.class).update("UPDATE worker SET created_at = ? WHERE id = ?", Timestamp.from(NOW), workerId);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertEquals(WorkerStatus.OFFLINE, repository(WorkerService.class).getWorker(workerId).status()));
        } finally {
            context.close();
            context = openContext();
        }
    }

    @Test
    void detectsRegistrationAndHeartbeatBoundaryAndKeepsReadsFreeOfTransitions() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        long workerId = readyWorker();
        JdbcTemplate sql = repository(JdbcTemplate.class);
        sql.update("UPDATE worker SET last_heartbeat_at = ? WHERE id = ?", Timestamp.from(now.minusSeconds(60)), workerId);
        assertEquals(WorkerStatus.IDLE, repository(WorkerService.class).getWorker(workerId).status());
        detector(now.minusNanos(1000), 100).detectWorker(workerId);
        assertEquals(WorkerStatus.IDLE, repository(WorkerService.class).getWorker(workerId).status());
        detector(now, 100).detectWorker(workerId);
        assertEquals(WorkerStatus.OFFLINE, repository(WorkerService.class).getWorker(workerId).status());
        detector(now.plusSeconds(1), 100).detectWorker(workerId);
        assertEquals(0, repository(WorkerService.class).getWorker(workerId).availableSlots());
        long registered = repository(WorkerService.class).register(new RegisterWorkerRequest("new", null, null));
        sql.update("UPDATE worker SET created_at = ? WHERE id = ?", Timestamp.from(now.minusSeconds(60)), registered);
        detector(now, 100).detectWorker(registered);
        assertEquals(WorkerStatus.OFFLINE, repository(WorkerService.class).getWorker(registered).status());
        repository(WorkerService.class).heartbeat(registered, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(WorkerStatus.IDLE, repository(WorkerService.class).getWorker(registered).status());
    }

    @Test
    void staleSlotCannotClaimBeforeDetectorRunsAndNewHeartbeatRestoresReadiness() {
        pendingJob(1);
        long workerId = readyWorker();
        repository(JdbcTemplate.class).update("UPDATE worker SET last_heartbeat_at = CURRENT_TIMESTAMP - INTERVAL '61 seconds' WHERE id = ?", workerId);
        assertTrue(repository(TaskAssignmentService.class).claim(workerId).isEmpty());
        repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        assertTrue(repository(TaskAssignmentService.class).claim(workerId).isPresent());
    }

    @Test
    void offlineKeepsValidLeaseAndExpiredCandidateDoesNotChangeTaskOrBudget() {
        pendingJob(1);
        long workerId = readyWorker();
        var claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        Instant boundary = claim.leaseExpiresAt().truncatedTo(ChronoUnit.MICROS);
        repository(JdbcTemplate.class).update("UPDATE worker SET last_heartbeat_at = ? WHERE id = ?", Timestamp.from(boundary.minusSeconds(61)), workerId);
        detector(boundary.minusNanos(1000), 100).detectWorker(workerId);
        assertEquals(WorkerStatus.OFFLINE, repository(WorkerService.class).getWorker(workerId).status());
        assertFalse(detector(boundary.minusNanos(1000), 100).detectAttempt(claim.attemptId()));
        assertTrue(detector(boundary, 100).detectAttempt(claim.attemptId()));
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        assertTrue(detector(boundary.plusSeconds(1), 100).detectAttempt(claim.attemptId()));
        var task = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
        assertEquals(TaskStatus.RUNNING, task.getStatus());
        assertEquals(0, task.getRetryCount());
        assertNull(task.getRetryAvailableAt());
        assertEquals(claim.attemptId(), task.getCurrentAttemptId());
        assertNull(repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getFinishedAt());
    }

    @Test
    void liveWorkerWithOmittedAttemptStillHasExpiredCandidateAndLateHeartbeatCannotReviveIt() {
        pendingJob(1);
        long workerId = readyWorker();
        var claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        repository(JdbcTemplate.class).update("UPDATE task_attempt SET lease_expires_at = ? WHERE id = ?", Timestamp.from(now), claim.attemptId());
        var workerService = repository(WorkerService.class);
        workerService.heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        assertTrue(detector(now, 100).detectAttempt(claim.attemptId()));
        var response = workerService.heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of(claim.attemptId())));
        assertEquals(List.of(claim.attemptId()), response.rejectedAttemptIds());
        assertEquals(now, repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getLeaseExpiresAt());
        // 후속 복구가 현재 참조를 해제한 상황에서도 이전 실행 보고는 슬롯을 점유한다.
        repository(JdbcTemplate.class).update("UPDATE task SET current_attempt_id = NULL WHERE id = ?", claim.taskId());
        workerService.heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of(claim.attemptId())));
        assertEquals(0, workerService.getWorker(workerId).availableSlots());
        assertFalse(detector(now, 100).detectAttempt(claim.attemptId()));
        workerService.heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(1, workerService.getWorker(workerId).availableSlots());
        long newWorkerId = workerService.register(new RegisterWorkerRequest("worker", 4, 1000L));
        assertNotEquals(workerId, newWorkerId);
    }

    @Test
    void heartbeatCommittedWhileDetectorWaitsIsRecheckedUnderWorkerAndJobLocks() throws Exception {
        pendingJob(1);
        long workerId = readyWorker();
        var claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var detection = detector(now, 100);
        repository(JdbcTemplate.class).update("UPDATE worker SET last_heartbeat_at = ? WHERE id = ?", Timestamp.from(now.minusSeconds(60)), workerId);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<?>[] pending = new Future<?>[1];
            transaction(em -> {
                repository(WorkerRepository.class).findByIdForUpdate(workerId).orElseThrow();
                pending[0] = executor.submit(() -> detection.detectWorker(workerId));
                assertThrows(TimeoutException.class, () -> pending[0].get(200, TimeUnit.MILLISECONDS));
                repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of()));
                return null;
            });
            pending[0].get(10, TimeUnit.SECONDS);
            assertEquals(WorkerStatus.BUSY, repository(WorkerService.class).getWorker(workerId).status());
            transaction(em -> {
                repository(JobRepository.class).findByIdForUpdate(repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getJobId());
                pending[0] = executor.submit(() -> detector(claim.leaseExpiresAt().truncatedTo(ChronoUnit.MICROS), 100)
                        .detectAttempt(claim.attemptId()));
                assertThrows(TimeoutException.class, () -> pending[0].get(200, TimeUnit.MILLISECONDS));
                repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of(claim.attemptId())));
                return null;
            });
            assertEquals(false, pending[0].get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void expiredCandidateBatchesAdvancePastUnchangedAttemptsAndExcludeReplacedOwnership() {
        pendingJob(1, 2, 3);
        var assignmentService = repository(TaskAssignmentService.class);
        var first = assignmentService.claim(readyWorker()).orElseThrow();
        var second = assignmentService.claim(readyWorker()).orElseThrow();
        var third = assignmentService.claim(readyWorker()).orElseThrow();
        assignmentService.start(second.attemptId(), repository(TaskAttemptRepository.class)
                .findById(second.attemptId()).orElseThrow().getWorkerId());
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        repository(JdbcTemplate.class).update("UPDATE task_attempt SET lease_expires_at = ?", Timestamp.from(now));
        var attemptRepository = repository(TaskAttemptRepository.class);
        var page = PageRequest.of(0, 1);
        assertEquals(List.of(first.attemptId()), attemptRepository.findExpiredCurrentIds(0, now, page));
        assertEquals(List.of(second.attemptId()), attemptRepository.findExpiredCurrentIds(first.attemptId(), now, page));
        assertEquals(List.of(third.attemptId()), attemptRepository.findExpiredCurrentIds(second.attemptId(), now, page));
        var detection = detector(now, 1);
        for (int scan = 0; scan < 5; scan++) detection.scan();
        assertEquals(3, attemptRepository.count());
        repository(JdbcTemplate.class).update("UPDATE task SET current_attempt_id = NULL WHERE id = ?", second.taskId());
        assertEquals(List.of(third.attemptId()), attemptRepository.findExpiredCurrentIds(first.attemptId(), now, page));
    }

    @Test
    void scanContinuesAfterRollbackAndRevisitsFailedCandidateAcrossBatches() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        long first = readyWorker();
        long second = readyWorker();
        JdbcTemplate sql = repository(JdbcTemplate.class);
        sql.update("UPDATE worker SET last_heartbeat_at = ?", Timestamp.from(now.minusSeconds(60)));
        sql.execute("CREATE FUNCTION reject_offline() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.id = " + first + " AND NEW.status = 'OFFLINE' THEN RAISE EXCEPTION '테스트용 장애'; END IF; RETURN NEW; END $$");
        sql.execute("CREATE TRIGGER reject_offline BEFORE UPDATE ON worker FOR EACH ROW EXECUTE FUNCTION reject_offline()");
        var detection = detector(now, 1);
        try {
            detection.scan();
            assertEquals(WorkerStatus.IDLE, repository(WorkerService.class).getWorker(first).status());
            detection.scan();
            assertEquals(WorkerStatus.OFFLINE, repository(WorkerService.class).getWorker(second).status());
        } finally {
            sql.execute("DROP TRIGGER reject_offline ON worker");
            sql.execute("DROP FUNCTION reject_offline()");
        }
        detection.scan();
        detection.scan();
        assertEquals(WorkerStatus.OFFLINE, repository(WorkerService.class).getWorker(first).status());
    }
}
