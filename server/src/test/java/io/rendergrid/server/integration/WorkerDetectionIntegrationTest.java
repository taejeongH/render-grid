package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.job.entity.*;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.entity.*;
import io.rendergrid.server.domain.task.repository.*;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.task.service.AttemptExecutionService;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.task.dto.FailAttemptRequest;
import io.rendergrid.server.domain.task.dto.ExecutionReportRequest;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.dto.CompleteOutputRequest;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.common.exception.BusinessException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.mockito.Mockito.*;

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
        return openContext(scheduled, "20ms");
    }

    private static ConfigurableApplicationContext openContext(boolean scheduled, String delay) {
        return new SpringApplicationBuilder(ServerApplication.class)
                .web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("integration", Map.ofEntries(
                                Map.entry("rendergrid.worker.api-token", "integration-token"),
                                Map.entry("rendergrid.worker.detection-enabled", Boolean.toString(scheduled)),
                                Map.entry("rendergrid.worker.detection-delay", delay),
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
                repository(PlatformTransactionManager.class), repository(JobService.class));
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
    void offlineKeepsValidLeaseAndExpiryRecoversOnce() {
        pendingJob(1);
        long workerId = readyWorker();
        var claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        Instant boundary = attempt(claim).getLeaseExpiresAt();
        repository(JdbcTemplate.class).update("UPDATE worker SET last_heartbeat_at = ? WHERE id = ?", Timestamp.from(boundary.minusSeconds(61)), workerId);
        detector(boundary.minusNanos(1000), 100).detectWorker(workerId);
        assertEquals(WorkerStatus.OFFLINE, repository(WorkerService.class).getWorker(workerId).status());
        assertFalse(detector(boundary.minusNanos(1000), 100).detectAttempt(claim.attemptId()));
        assertTrue(detector(boundary, 100).detectAttempt(claim.attemptId()));
        assertFalse(detector(boundary.plusSeconds(1), 100).detectAttempt(claim.attemptId()));
        var task = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
        assertEquals(TaskStatus.PENDING, task.getStatus());
        assertEquals(1, task.getRetryCount());
        assertFalse(task.getRetryAvailableAt().isBefore(boundary.plusSeconds(10)));
        assertEquals(claim.attemptId(), task.getCurrentAttemptId());
        assertEquals(boundary, repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getFinishedAt());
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
        // 활성 실행과 슬롯 1을 함께 보고하는 요청은 기존 계약대로 거부한다.
        assertThrows(BusinessException.class, () -> new HeartbeatRequest(1, null, null, List.of(claim.attemptId())));
        // 복구는 현재 참조를 유지하며 이전 실행을 보고하는 동안 슬롯은 반환하지 않는다.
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
        assertTrue(attemptRepository.findExpiredCurrentIds(first.attemptId(), now, page).isEmpty());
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
    private static Task task(ClaimTaskResponse claim) {
        return repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
    }

    private static TaskAttempt attempt(ClaimTaskResponse claim) {
        return repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow();
    }

    private static Instant expireNow(ClaimTaskResponse claim) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        repository(JdbcTemplate.class).update("UPDATE task_attempt SET lease_expires_at = ? WHERE id = ?",
                Timestamp.from(now), claim.attemptId());
        return now;
    }

    private static void upload(ClaimTaskResponse claim, long workerId) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", bytes);
        repository(OutputService.class).upload(claim.attemptId(), workerId, new ByteArrayInputStream(bytes.toByteArray()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void assignedAndRunningRecoverySharesBudgetAndPreservesDiagnostics(boolean running) {
        pendingJob(1);
        long workerId = readyWorker();
        var claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        if (running) repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        repository(AttemptExecutionService.class).report(claim.attemptId(), workerId,
                new ExecutionReportRequest(100L, 1, "RENDER_ERROR", "원본 진단"));
        for (int retry = 0; retry <= 3; retry++) {
            repository(JdbcTemplate.class).update("UPDATE task SET retry_count = ? WHERE id = ?", retry, claim.taskId());
            Instant now = expireNow(claim);
            assertTrue(detector(now, 100).detectAttempt(claim.attemptId()));
            assertEquals(AttemptStatus.EXPIRED, attempt(claim).getStatus());
            assertEquals("원본 진단", attempt(claim).getErrorMessage());
            assertEquals(100L, attempt(claim).getExecutionDurationMillis());
            assertFalse(detector(now.plusSeconds(1), 100).detectAttempt(claim.attemptId()));
            assertEquals(now, attempt(claim).getFinishedAt());
            if (retry < 3) {
                assertEquals(TaskStatus.PENDING, task(claim).getStatus());
                assertEquals(retry + 1, task(claim).getRetryCount());
                long base = 10L << retry;
                assertFalse(task(claim).getRetryAvailableAt().isBefore(now.plusSeconds(base)));
                assertFalse(task(claim).getRetryAvailableAt().isAfter(now.plusMillis(base * 1200)));
                // 다음 반복은 새 실행 대신 같은 준비 상태를 만들며 예산별 경계를 독립 검증한다.
                repository(JdbcTemplate.class).update("UPDATE task SET status = 'RUNNING' WHERE id = ?", claim.taskId());
                repository(JdbcTemplate.class).update("UPDATE task_attempt SET status = ? WHERE id = ?",
                        running ? "RUNNING" : "ASSIGNED", claim.attemptId());
            } else {
                assertEquals(TaskStatus.FAILED, task(claim).getStatus());
                assertNull(task(claim).getRetryAvailableAt());
            }
        }
    }

    @Test
    void normalFailureAndRecoveryShareBudgetAndSuccessfulOutputSurvivesManualRetry() throws Exception {
        Job job = pendingJob(1, 2);
        var assignments = repository(TaskAssignmentService.class);
        long successfulWorker = readyWorker();
        var success = assignments.claim(successfulWorker).orElseThrow();
        assignments.start(success.attemptId(), successfulWorker);
        upload(success, successfulWorker);
        repository(OutputService.class).complete(success.attemptId(), successfulWorker, new CompleteOutputRequest("PNG"));
        long workerId = readyWorker();
        var failed = assignments.claim(workerId).orElseThrow();
        repository(TaskFailureService.class).fail(failed.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null));
        assertFalse(detector(Instant.now().plusSeconds(120), 100).detectAttempt(failed.attemptId()));
        assertEquals(1, task(failed).getRetryCount());
        for (int retry = 1; retry <= 3; retry++) {
            repository(JdbcTemplate.class).update("UPDATE task SET retry_available_at = NULL WHERE id = ?", failed.taskId());
            workerId = readyWorker();
            failed = assignments.claim(workerId).orElseThrow();
            assertTrue(detector(expireNow(failed), 100).detectAttempt(failed.attemptId()));
        }
        assertEquals(JobStatus.PARTIALLY_COMPLETED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertEquals(1, repository(RenderOutputRepository.class).count());
        assertFalse(detector(Instant.now().plusSeconds(120), 100).detectAttempt(success.attemptId()));
        repository(TaskFailureService.class).retry(job.getId());
        assertEquals(2, task(failed).getExecutionRound());
        assertEquals(0, task(failed).getRetryCount());
        assertNull(task(failed).getCurrentAttemptId());
        assertEquals(1, repository(RenderOutputRepository.class).count());
        assertEquals(5, repository(TaskAttemptRepository.class).count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationAndRecoveryInBothOrdersAreIdempotent(boolean confirmFirst) {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        var claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        var cancellation = repository(TaskCancellationService.class);
        cancellation.cancel(job.getId());
        Instant now = expireNow(claim);
        if (confirmFirst) cancellation.confirm(claim.attemptId(), workerId);
        assertEquals(!confirmFirst, detector(now, 100).detectAttempt(claim.attemptId()));
        Instant finished = attempt(claim).getFinishedAt();
        cancellation.confirm(claim.attemptId(), workerId);
        assertEquals(confirmFirst ? AttemptStatus.CANCELLED : AttemptStatus.EXPIRED, attempt(claim).getStatus());
        assertEquals(finished, attempt(claim).getFinishedAt());
        assertEquals(0, task(claim).getRetryCount());
        assertEquals(JobStatus.CANCELLED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertThrows(BusinessException.class, () -> cancellation.confirm(claim.attemptId(), workerId + 1000));
        assertTrue(repository(TaskAssignmentService.class).claim(readyWorker()).isEmpty());
    }

    @Test
    void recoveryBeforeCancelCancelsReservedRetryWithoutChangingExpiredHistory() {
        Job job = pendingJob(1);
        var claim = repository(TaskAssignmentService.class).claim(readyWorker()).orElseThrow();
        Instant now = expireNow(claim);
        detector(now, 100).detectAttempt(claim.attemptId());
        repository(TaskCancellationService.class).cancel(job.getId());
        assertEquals(TaskStatus.CANCELLED, task(claim).getStatus());
        assertEquals(1, task(claim).getRetryCount());
        assertNull(task(claim).getRetryAvailableAt());
        assertEquals(now, attempt(claim).getFinishedAt());
    }

    @Test
    void recoveryRejectsEveryLateMutationAndReassignsOnlyAfterBackoff() throws Exception {
        pendingJob(1);
        long workerId = readyWorker();
        var assignments = repository(TaskAssignmentService.class);
        var claim = assignments.claim(workerId).orElseThrow();
        assignments.start(claim.attemptId(), workerId);
        // DB 미확정 파일이 있어도 복구는 결과로 승격하거나 지우지 않는다.
        upload(claim, workerId);
        Instant now = expireNow(claim);
        detector(now, 100).detectAttempt(claim.attemptId());
        var execution = repository(AttemptExecutionService.class);
        assertThrows(BusinessException.class, () -> assignments.start(claim.attemptId(), workerId));
        assertThrows(BusinessException.class, () -> execution.report(claim.attemptId(), workerId, new ExecutionReportRequest(1L, 0, null, null)));
        assertThrows(BusinessException.class, () -> execution.storeLog(claim.attemptId(), workerId, new ByteArrayInputStream(new byte[0])));
        assertThrows(BusinessException.class, () -> repository(TaskFailureService.class).fail(claim.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null)));
        assertThrows(BusinessException.class, () -> upload(claim, workerId));
        assertThrows(BusinessException.class, () -> repository(OutputService.class).complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")));
        assertEquals(0, repository(RenderOutputRepository.class).count());
        assertTrue(Files.exists(storage.resolve("outputs/attempt-results/" + claim.attemptId() + "/result")));
        long replacementWorker = readyWorker();
        assertTrue(assignments.claim(replacementWorker).isEmpty());
        repository(JdbcTemplate.class).update("UPDATE task SET retry_available_at = ? WHERE id = ?", Timestamp.from(now), claim.taskId());
        var replacement = assignments.claim(replacementWorker).orElseThrow();
        assertNotEquals(claim.attemptId(), replacement.attemptId());
        assertEquals(2, attempt(replacement).getAttemptNumber());
        assertFalse(detector(now.plusSeconds(120), 100).detectAttempt(claim.attemptId()));
        assertEquals(replacement.attemptId(), task(claim).getCurrentAttemptId());
        assertEquals(1, task(claim).getRetryCount());
    }

    @Test
    void failedRecoveryRollsBackBudgetAndAggregateAndNextScanRevisitsIt() {
        pendingJob(1, 2);
        var assignments = repository(TaskAssignmentService.class);
        var first = assignments.claim(readyWorker()).orElseThrow();
        var second = assignments.claim(readyWorker()).orElseThrow();
        Instant now = expireNow(first);
        expireNow(second);
        JdbcTemplate sql = repository(JdbcTemplate.class);
        sql.execute("CREATE FUNCTION reject_recovery() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.id = " + first.taskId() + " AND NEW.status = 'PENDING' THEN RAISE EXCEPTION '테스트용 복구 장애'; END IF; RETURN NEW; END $$");
        sql.execute("CREATE TRIGGER reject_recovery BEFORE UPDATE ON task FOR EACH ROW EXECUTE FUNCTION reject_recovery()");
        var detection = detector(now.plusSeconds(1), 1);
        try {
            detection.scan();
            assertEquals(AttemptStatus.ASSIGNED, attempt(first).getStatus());
            assertEquals(0, task(first).getRetryCount());
            assertNull(attempt(first).getFinishedAt());
            detection.scan();
            assertEquals(AttemptStatus.EXPIRED, attempt(second).getStatus());
        } finally {
            sql.execute("DROP TRIGGER reject_recovery ON task");
            sql.execute("DROP FUNCTION reject_recovery()");
        }
        detection.scan();
        detection.scan();
        assertEquals(AttemptStatus.EXPIRED, attempt(first).getStatus());
        assertEquals(1, task(first).getRetryCount());
        assertEquals(1, task(second).getRetryCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"complete", "fail", "cancel", "confirm", "claim"})
    void queuedRecoveryRechecksCommittedStateUnderSameJobLock(String action) throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        var assignments = repository(TaskAssignmentService.class);
        var claim = assignments.claim(workerId).orElseThrow();
        assignments.start(claim.attemptId(), workerId);
        upload(claim, workerId);
        if (action.equals("confirm")) repository(TaskCancellationService.class).cancel(job.getId());
        // 다른 트랜잭션이 Job 잠금을 기다리는 동안 선행 API를 확정한 뒤 재검증을 확인한다.
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<?>[] waiting = new Future<?>[1];
            long ready = readyWorker();
            transaction(em -> {
                repository(JobRepository.class).findByIdForUpdate(job.getId()).orElseThrow();
                waiting[0] = executor.submit(() -> detector(claim.leaseExpiresAt().plusSeconds(1), 100).detectAttempt(claim.attemptId()));
                assertThrows(TimeoutException.class, () -> waiting[0].get(200, TimeUnit.MILLISECONDS));
                switch (action) {
                    case "complete" -> {
                        try { repository(OutputService.class).complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")); }
                        catch (Exception failure) { throw new RuntimeException(failure); }
                    }
                    case "fail" -> repository(TaskFailureService.class).fail(claim.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null));
                    case "cancel" -> repository(TaskCancellationService.class).cancel(job.getId());
                    case "confirm" -> repository(TaskCancellationService.class).confirm(claim.attemptId(), workerId);
                    // 지금 배정할 프레임이 없으면 다른 요청의 Job Lock을 기다릴 필요가 없다.
                    case "claim" -> assertTrue(assertDoesNotThrow(() -> executor.submit(() -> assignments.claim(ready))
                            .get(5, TimeUnit.SECONDS)).isEmpty());
                    default -> throw new IllegalStateException("알 수 없는 테스트 동작입니다.");
                }
                return null;
            });
            assertEquals(action.equals("cancel") || action.equals("claim"), waiting[0].get(10, TimeUnit.SECONDS));
        }
        if (action.equals("complete")) assertEquals(1, repository(RenderOutputRepository.class).count());
        if (action.equals("fail")) assertEquals(1, task(claim).getRetryCount());
        if (action.equals("cancel") || action.equals("confirm")) assertEquals(TaskStatus.CANCELLED, task(claim).getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"complete", "fail", "heartbeat", "cancel", "confirm", "claim"})
    void apiWaitingBehindRecoverySeesOnlyCommittedRecovery(String action) throws Exception {
        Job job = pendingJob(1, 2);
        long workerId = readyWorker();
        var assignments = repository(TaskAssignmentService.class);
        var claim = assignments.claim(workerId).orElseThrow();
        if (!action.equals("claim")) {
            repository(JdbcTemplate.class).update("UPDATE task SET retry_available_at = CURRENT_TIMESTAMP + INTERVAL '1 hour' WHERE job_id = ? AND frame_number = 2", job.getId());
        }
        assignments.start(claim.attemptId(), workerId);
        upload(claim, workerId);
        if (action.equals("confirm")) repository(TaskCancellationService.class).cancel(job.getId());
        Instant now = expireNow(claim);
        CountDownLatch aggregating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        JobService original = repository(JobService.class);
        JobService gated = mock(JobService.class);
        doAnswer(invocation -> {
            if (action.equals("claim")) {
                // 다른 claim은 커밋 전의 2번 프레임을 후보로 고르더라도 Job Lock을 얻은 뒤 새 상태를 읽어야 한다.
                repository(JdbcTemplate.class).update("UPDATE task SET retry_available_at = CURRENT_TIMESTAMP + INTERVAL '1 hour' WHERE job_id = ? AND frame_number = 2", job.getId());
            }
            aggregating.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            original.aggregateJobStatus(job.getId());
            return null;
        }).when(gated).aggregateJobStatus(job.getId());
        var detection = new WorkerDetectionService(repository(WorkerRepository.class), repository(TaskAttemptRepository.class),
                repository(TaskRepository.class), repository(JobRepository.class),
                new WorkerProperties("test-token", Duration.ofSeconds(60)), Clock.fixed(now, ZoneOffset.UTC),
                repository(PlatformTransactionManager.class), gated);
        long nextWorker = readyWorker();
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Boolean> recovery = executor.submit(() -> detection.detectAttempt(claim.attemptId()));
            try {
                assertTrue(aggregating.await(10, TimeUnit.SECONDS));
                Future<?> api = executor.submit(() -> {
                    switch (action) {
                        case "complete" -> assertThrows(BusinessException.class, () -> repository(OutputService.class)
                                .complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")));
                        case "fail" -> assertThrows(BusinessException.class, () -> repository(TaskFailureService.class)
                                .fail(claim.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null)));
                        case "heartbeat" -> assertEquals(List.of(claim.attemptId()), repository(WorkerService.class)
                                .heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of(claim.attemptId()))).rejectedAttemptIds());
                        case "cancel" -> repository(TaskCancellationService.class).cancel(job.getId());
                        case "confirm" -> repository(TaskCancellationService.class).confirm(claim.attemptId(), workerId);
                        case "claim" -> assertTrue(assignments.claim(nextWorker).isEmpty());
                        default -> throw new IllegalStateException("알 수 없는 테스트 동작입니다.");
                    }
                });
                assertThrows(TimeoutException.class, () -> api.get(200, TimeUnit.MILLISECONDS));
                release.countDown();
                assertTrue(recovery.get(10, TimeUnit.SECONDS));
                api.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertEquals(AttemptStatus.EXPIRED, attempt(claim).getStatus());
        assertEquals(now, attempt(claim).getFinishedAt());
        assertEquals(action.equals("confirm") ? 0 : 1, task(claim).getRetryCount());
        assertEquals(0, repository(RenderOutputRepository.class).count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void startupScanPreservesValidLeaseAndResumesExpiredAttemptWithoutResettingReservation(boolean running) {
        pendingJob(1);
        long validWorker = readyWorker();
        var valid = repository(TaskAssignmentService.class).claim(validWorker).orElseThrow();
        Instant persistedValidLease = attempt(valid).getLeaseExpiresAt();
        pendingJob(1);
        long expiredWorker = readyWorker();
        var expired = repository(TaskAssignmentService.class).claim(expiredWorker).orElseThrow();
        if (running) repository(TaskAssignmentService.class).start(expired.attemptId(), expiredWorker);
        expireNow(expired);
        // 기동 검사가 실제로 수행됐는지 주기 검사와 분리하려고 주기를 1시간으로 둔다.
        context.close();
        context = openContext(true, "1h");
        try {
            assertEquals(AttemptStatus.ASSIGNED, attempt(valid).getStatus());
            assertEquals(persistedValidLease, attempt(valid).getLeaseExpiresAt());
            assertEquals(0, task(valid).getRetryCount());
            assertEquals(AttemptStatus.EXPIRED, attempt(expired).getStatus());
            assertEquals(TaskStatus.PENDING, task(expired).getStatus());
            assertEquals(1, task(expired).getRetryCount());
            Instant reservedAt = task(expired).getRetryAvailableAt();
            Instant finishedAt = attempt(expired).getFinishedAt();
            context.close();
            context = openContext(true, "1h");
            assertEquals(reservedAt, task(expired).getRetryAvailableAt());
            assertEquals(finishedAt, attempt(expired).getFinishedAt());
            assertEquals(1, task(expired).getRetryCount());
            assertEquals(1, task(expired).getExecutionRound());
            assertEquals(2, repository(TaskAttemptRepository.class).count());
            assertEquals(List.of(expired.attemptId()), repository(WorkerService.class)
                    .heartbeat(expiredWorker, new HeartbeatRequest(0, null, null, List.of(expired.attemptId()))).rejectedAttemptIds());
            assertEquals(1, repository(WorkerService.class)
                    .heartbeat(validWorker, new HeartbeatRequest(0, null, null, List.of(valid.attemptId()))).renewedLeases().size());
        } finally {
            context.close();
            context = openContext();
        }
    }

    @Test
    void restartAfterPartialScanCommitRetriesRolledBackJobOnly() {
        pendingJob(1);
        var first = repository(TaskAssignmentService.class).claim(readyWorker()).orElseThrow();
        pendingJob(1);
        var second = repository(TaskAssignmentService.class).claim(readyWorker()).orElseThrow();
        expireNow(first);
        expireNow(second);
        JdbcTemplate sql = repository(JdbcTemplate.class);
        sql.execute("CREATE FUNCTION reject_restart_recovery() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.id = "
                + second.taskId() + " AND NEW.status = 'PENDING' THEN RAISE EXCEPTION '테스트용 재기동 복구 장애'; END IF; RETURN NEW; END $$");
        sql.execute("CREATE TRIGGER reject_restart_recovery BEFORE UPDATE ON task FOR EACH ROW EXECUTE FUNCTION reject_restart_recovery()");
        try {
            context.close();
            context = openContext(true, "1h");
            assertEquals(AttemptStatus.EXPIRED, attempt(first).getStatus());
            assertEquals(1, task(first).getRetryCount());
            Instant reservedAt = task(first).getRetryAvailableAt();
            assertEquals(AttemptStatus.ASSIGNED, attempt(second).getStatus());
            assertEquals(0, task(second).getRetryCount());
            assertNull(attempt(second).getFinishedAt());
            repository(JdbcTemplate.class).execute("DROP TRIGGER reject_restart_recovery ON task");
            repository(JdbcTemplate.class).execute("DROP FUNCTION reject_restart_recovery()");
            context.close();
            context = openContext(true, "1h");
            assertEquals(reservedAt, task(first).getRetryAvailableAt());
            assertEquals(1, task(first).getRetryCount());
            assertEquals(AttemptStatus.EXPIRED, attempt(second).getStatus());
            assertEquals(1, task(second).getRetryCount());
        } finally {
            repository(JdbcTemplate.class).execute("DROP TRIGGER IF EXISTS reject_restart_recovery ON task");
            repository(JdbcTemplate.class).execute("DROP FUNCTION IF EXISTS reject_restart_recovery()");
            context.close();
            context = openContext();
        }
    }
}
