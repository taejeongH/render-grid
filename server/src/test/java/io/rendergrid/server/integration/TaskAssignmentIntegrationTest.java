package io.rendergrid.server.integration;

import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.worker.entity.WorkerStatus;
import io.rendergrid.server.domain.worker.service.WorkerService;
import io.rendergrid.server.domain.worker.service.WorkerDetectionService;
import io.rendergrid.server.domain.worker.dto.HeartbeatRequest;
import io.rendergrid.server.domain.worker.dto.RegisterWorkerRequest;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import io.rendergrid.server.ServerApplication;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskSelectionService;
import io.rendergrid.server.domain.task.service.TaskReceiveEligibilityService;
import org.springframework.transaction.IllegalTransactionStateException;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.dto.FailAttemptRequest;
import io.rendergrid.server.domain.task.dto.MemoryUsage;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.task.dto.ExecutionReportRequest;
import io.rendergrid.server.domain.task.service.AttemptExecutionService;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import java.security.MessageDigest;
import java.util.HexFormat;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.output.dto.CompleteOutputRequest;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.InputStream;
import java.sql.Timestamp;
import java.util.Arrays;
import javax.imageio.ImageIO;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.io.ByteArrayInputStream;
import io.rendergrid.server.common.exception.BusinessException;
import java.util.Optional;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.data.domain.PageRequest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("postgres")
class TaskAssignmentIntegrationTest {
    @Test void lostOomFailureRequestStillUsesPersistedEvidenceDuringLeaseRecovery() {
        pendingJob(1);
        long small = memoryWorker(1024);
        var claim = repository(TaskAssignmentService.class).claim(small).orElseThrow();
        var usage = new MemoryUsage(1024, 1100, 1, 1);
        repository(AttemptExecutionService.class).report(claim.attemptId(), small,
                new ExecutionReportRequest(100L, 137, "MEMORY_LIMIT_EXCEEDED", "메모리 부족", usage));
        context.getBean(JdbcTemplate.class).update("UPDATE task_attempt SET lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?", claim.attemptId());
        assertTrue(repository(WorkerDetectionService.class).detectAttempt(claim.attemptId()));
        Task task = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
        assertEquals(TaskStatus.FAILED, task.getStatus());
        assertEquals(1025L, task.getMinimumRenderBudgetBytes());
        assertEquals(AttemptStatus.EXPIRED, repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getStatus());
        assertFalse(repository(WorkerDetectionService.class).detectAttempt(claim.attemptId()));
    }

    @Test void localOomRetriesOnlyOnLargerBudgetAndPreservesEvidenceAcrossDuplicateReports() {
        pendingJob(1);
        long small = memoryWorker(1024);
        long equal = memoryWorker(1024);
        long large = memoryWorker(2048);
        long legacy = readyWorker();
        var assignment = repository(TaskAssignmentService.class);
        var claim = assignment.claim(small).orElseThrow();
        var usage = new MemoryUsage(1024, 1100, 1, 1);
        var failure = new FailAttemptRequest("MEMORY_LIMIT_EXCEEDED", "메모리 부족", usage);
        repository(AttemptExecutionService.class).report(claim.attemptId(), small,
                new ExecutionReportRequest(100L, 137, failure.failureReason(), failure.errorMessage(), usage));
        var failures = repository(TaskFailureService.class);
        failures.fail(claim.attemptId(), small, failure);
        failures.fail(claim.attemptId(), small, failure);
        Task task = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
        assertEquals(TaskStatus.PENDING, task.getStatus());
        assertEquals(1025L, task.getMinimumRenderBudgetBytes());
        assertEquals(1, task.getRetryCount());
        assertEquals(usage, MemoryUsage.from(repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow()));
        context.getBean(JdbcTemplate.class).update("UPDATE task SET retry_available_at = CURRENT_TIMESTAMP WHERE id = ?", task.getId());
        repository(WorkerService.class).heartbeat(small, new HeartbeatRequest(1, null, null, List.of()));
        assertTrue(assignment.claim(small).isEmpty());
        assertTrue(assignment.claim(equal).isEmpty());
        assertTrue(assignment.claim(legacy).isEmpty());
        assertEquals(task.getId(), assignment.claim(large).orElseThrow().taskId());
        assertThrows(BusinessException.class, () -> failures.fail(claim.attemptId(), small, failure));
    }

    @Test void noLargerBudgetEndsTaskAndManualRetryRequiresEnvironmentRepair() {
        Job job = pendingJob(1);
        long small = memoryWorker(1024);
        var claim = repository(TaskAssignmentService.class).claim(small).orElseThrow();
        var failures = repository(TaskFailureService.class);
        failures.fail(claim.attemptId(), small, new FailAttemptRequest("MEMORY_LIMIT_EXCEEDED", null,
                new MemoryUsage(1024, 1100, 1, 1)));
        assertEquals(TaskStatus.FAILED, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getStatus());
        assertEquals(JobStatus.FAILED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertThrows(BusinessException.class, () -> failures.retry(job.getId()));
        long larger = memoryWorker(2048);
        failures.retry(job.getId());
        assertEquals(claim.taskId(), repository(TaskAssignmentService.class).claim(larger).orElseThrow().taskId());
    }

    @Test void unknownKillRemainsOrdinaryRetryAndOomEvidenceCannotSpoofRegisteredLimit() {
        pendingJob(1);
        long worker = memoryWorker(1024);
        var claim = repository(TaskAssignmentService.class).claim(worker).orElseThrow();
        var failures = repository(TaskFailureService.class);
        assertThrows(BusinessException.class, () -> failures.fail(claim.attemptId(), worker,
                new FailAttemptRequest("MEMORY_LIMIT_EXCEEDED", null, new MemoryUsage(2048, 2100, 1, 1))));
        failures.fail(claim.attemptId(), worker, new FailAttemptRequest("RENDER_ERROR", "종료 코드 137"));
        Task task = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
        assertEquals(TaskStatus.PENDING, task.getStatus());
        assertNull(task.getMinimumRenderBudgetBytes());
    }

    private static long memoryWorker(long budget) {
        var service = repository(WorkerService.class);
        long id = service.register(new RegisterWorkerRequest("isolated-worker", 4, 4096L, budget));
        service.heartbeat(id, new HeartbeatRequest(1, null, null, List.of()));
        return id;
    }

    @Test void receiveReadinessCheckReturnsWithoutReservingSlotOrLeavingTransactionOpen() {
        pendingJob(1);
        long workerId = readyWorker();
        var eligibility = repository(TaskReceiveEligibilityService.class);
        eligibility.requireReady(workerId);
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(1, repository(WorkerRepository.class).findById(workerId).orElseThrow().getAvailableSlots());
        assertEquals(0, repository(TaskAttemptRepository.class).count());
        repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        assertThrows(BusinessException.class, () -> eligibility.requireReady(workerId));
    }

    @Test void selectionRequiresTheAssignmentTransaction() {
        pendingJob(1);
        assertThrows(IllegalTransactionStateException.class,
                () -> repository(TaskSelectionService.class).selectForAssignment());
        assertEquals(0, repository(TaskAttemptRepository.class).count());
    }

    private record CandidateFixture(Job job, ClaimTaskResponse source, ResultCandidateRequest request) {}

    private CandidateFixture expiredCandidate() throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse source = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(source.attemptId(), workerId);
        context.getBean(JdbcTemplate.class).update("UPDATE task_attempt SET lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?", source.attemptId());
        repository(WorkerDetectionService.class).detectAttempt(source.attemptId());
        assertEquals(TaskStatus.PENDING, repository(TaskRepository.class).findById(source.taskId()).orElseThrow().getStatus());
        byte[] bytes = png();
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var request = new ResultCandidateRequest(source.inputFingerprint(), source.executionRound(), "PNG", bytes.length, hash);
        ResultCandidateService candidates = repository(ResultCandidateService.class);
        candidates.confirmStopped(source.attemptId(), source.recoverySecret());
        candidates.upload(source.attemptId(), source.recoverySecret(), request, new ByteArrayInputStream(bytes));
        return new CandidateFixture(job, source, request);
    }

    @Test void candidateAndUserCancellationRespectBothCommittedOrders() throws Exception {
        for (boolean cancellationFirst : List.of(true, false)) {
            clearFixtures();
            CandidateFixture fixture = expiredCandidate();
            ResultCandidateService candidates = repository(ResultCandidateService.class);
            TaskCancellationService cancellation = repository(TaskCancellationService.class);
            if (cancellationFirst) {
                cancellation.cancel(fixture.job().getId());
                assertEquals("CANCELLED", candidates.adopt(fixture.source().attemptId(), fixture.source().recoverySecret(), fixture.request()).status());
                assertEquals(0, repository(RenderOutputRepository.class).count());
                assertEquals(JobStatus.CANCELLED, repository(JobRepository.class).findById(fixture.job().getId()).orElseThrow().getStatus());
            } else {
                assertEquals("ACCEPTED", candidates.adopt(fixture.source().attemptId(), fixture.source().recoverySecret(), fixture.request()).status());
                var refusal = assertThrows(BusinessException.class, () -> cancellation.cancel(fixture.job().getId()));
                assertEquals("JOB_CANCEL_NOT_ALLOWED", refusal.getErrorCode().getCode());
                assertEquals(1, repository(RenderOutputRepository.class).count());
                assertEquals(JobStatus.COMPLETED, repository(JobRepository.class).findById(fixture.job().getId()).orElseThrow().getStatus());
            }
        }
    }

    @Test void candidateCommitFailureRollsBackStateAndKeepsPrivateFileForRetry() throws Exception {
        CandidateFixture fixture = expiredCandidate();
        ResultCandidateService candidates = repository(ResultCandidateService.class);
        Path stored = repository(OutputStorage.class).file(fixture.source().attemptId());
        byte[] original = Files.readAllBytes(stored);
        Task before = repository(TaskRepository.class).findById(fixture.source().taskId()).orElseThrow();
        IllegalStateException commitFailure = new IllegalStateException("후보 채택 커밋 실패 주입");
        assertSame(commitFailure, assertThrows(IllegalStateException.class, () -> transaction(em -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) { throw commitFailure; }
            });
            try { candidates.adopt(fixture.source().attemptId(), fixture.source().recoverySecret(), fixture.request()); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
            return null;
        })));
        Task after = repository(TaskRepository.class).findById(fixture.source().taskId()).orElseThrow();
        assertEquals(TaskStatus.PENDING, after.getStatus());
        assertEquals(before.getRetryCount(), after.getRetryCount());
        assertEquals(before.getRetryAvailableAt(), after.getRetryAvailableAt());
        assertEquals(0, repository(RenderOutputRepository.class).count());
        assertArrayEquals(original, Files.readAllBytes(stored));
        assertEquals("ACCEPTED", candidates.adopt(fixture.source().attemptId(), fixture.source().recoverySecret(), fixture.request()).status());
        assertEquals(1, repository(RenderOutputRepository.class).count());
    }

    @Test void lostStopResponseRemainsIdempotentUntilDeletionThenIdentifiesOnlyRemovedPastTarget() throws Exception {
        CandidateFixture fixture = expiredCandidate();
        ResultCandidateService candidates = repository(ResultCandidateService.class);
        long attemptId = fixture.source().attemptId();
        long taskId = fixture.source().taskId();
        Instant observed = repository(TaskAttemptRepository.class).findById(attemptId).orElseThrow().getExecutionStoppedAt();
        // 앞선 성공 응답을 잃었다고 가정하고 동일 종료 보고를 다시 보낸다.
        candidates.confirmStopped(attemptId, fixture.source().recoverySecret(), taskId);
        assertEquals(observed, repository(TaskAttemptRepository.class).findById(attemptId).orElseThrow().getExecutionStoppedAt());
        candidates.adopt(attemptId, fixture.source().recoverySecret(), fixture.request());
        repository(JobDeletionService.class).delete(fixture.job().getId());
        var removed = assertThrows(BusinessException.class, () -> candidates.confirmStopped(attemptId, fixture.source().recoverySecret(), taskId));
        assertEquals("RESULT_RECOVERY_TARGET_REMOVED", removed.getErrorCode().getCode());
        assertFalse(repository(TaskAttemptRepository.class).existsById(attemptId));
        assertFalse(repository(TaskRepository.class).existsById(taskId));
    }

    @Test void candidateAndReplacementCompletionRaceKeepsOneOutputAndTracksStopUntilConfirmation() throws Exception {
        Job job = pendingJob(1);
        long oldWorkerId = readyWorker();
        TaskAssignmentService assignment = repository(TaskAssignmentService.class);
        ClaimTaskResponse old = assignment.claim(oldWorkerId).orElseThrow();
        assertNotNull(old.recoverySecret());
        assertFalse(old.toString().contains(old.recoverySecret()));
        assertTrue(assignment.claim(oldWorkerId).isEmpty());
        assignment.start(old.attemptId(), oldWorkerId);
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        jdbc.update("UPDATE task_attempt SET status = 'EXPIRED', lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?", old.attemptId());
        jdbc.update("UPDATE task SET status = 'PENDING' WHERE id = ?", old.taskId());
        long newWorkerId = readyWorker();
        ClaimTaskResponse replacement = assignment.claim(newWorkerId).orElseThrow();
        assignment.start(replacement.attemptId(), newWorkerId);
        byte[] bytes = png();
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        ResultCandidateRequest request = new ResultCandidateRequest(old.inputFingerprint(), old.executionRound(), "PNG", bytes.length, hash);
        ResultCandidateService candidates = repository(ResultCandidateService.class);
        candidates.confirmStopped(old.attemptId(), old.recoverySecret());
        candidates.upload(old.attemptId(), old.recoverySecret(), request, new ByteArrayInputStream(bytes));
        repository(OutputService.class).upload(replacement.attemptId(), newWorkerId, new ByteArrayInputStream(bytes));
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<String> adopted = executor.submit(() -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                return candidates.adopt(old.attemptId(), old.recoverySecret(), request).status();
            });
            Future<Boolean> completed = executor.submit(() -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                try { repository(OutputService.class).complete(replacement.attemptId(), newWorkerId, new CompleteOutputRequest("PNG")); return true; }
                catch (BusinessException failure) { assertEquals("TASK_OWNERSHIP_INVALID", failure.getErrorCode().getCode()); return false; }
            });
            go.countDown();
            boolean newWon = completed.get(10, TimeUnit.SECONDS);
            assertEquals(newWon ? "ALREADY_COMPLETED" : "ACCEPTED", adopted.get(10, TimeUnit.SECONDS));
            assertEquals(1, repository(RenderOutputRepository.class).count());
            assertEquals(newWon ? replacement.attemptId() : old.attemptId(), repository(RenderOutputRepository.class).findByTaskId(old.taskId()).orElseThrow().getAttemptId());
            assertEquals(TaskStatus.COMPLETED, repository(TaskRepository.class).findById(old.taskId()).orElseThrow().getStatus());
            assertEquals(JobStatus.COMPLETED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
            if (!newWon) {
                var response = repository(WorkerService.class).heartbeat(newWorkerId, new HeartbeatRequest(1, null, null, List.of()));
                assertEquals(List.of(replacement.attemptId()), response.cancelAttemptIds());
                assertEquals(0, repository(WorkerRepository.class).findById(newWorkerId).orElseThrow().getAvailableSlots());
                var refused = assertThrows(BusinessException.class, () -> repository(JobDeletionService.class).delete(job.getId()));
                assertEquals("JOB_EXECUTION_STOP_PENDING", refused.getErrorCode().getCode());
                repository(TaskCancellationService.class).confirm(replacement.attemptId(), newWorkerId);
                assertNotNull(repository(TaskAttemptRepository.class).findById(replacement.attemptId()).orElseThrow().getStopConfirmedAt());
                assertEquals("ACCEPTED", candidates.adopt(old.attemptId(), old.recoverySecret(), request).status());
            }
        }
    }
    @Test
    void completionAndFailureRaceAcceptsOneTransitionAndNeverInvalidatesCommittedOutput() throws Exception {
        pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        repository(OutputService.class).upload(claim.attemptId(), workerId, new ByteArrayInputStream(png()));
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Boolean> completed = executor.submit(() -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                try { repository(OutputService.class).complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")); return true; }
                catch (BusinessException conflict) { assertEquals("TASK_OWNERSHIP_INVALID", conflict.getErrorCode().getCode()); return false; }
            });
            Future<Boolean> failed = executor.submit(() -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                try { repository(TaskFailureService.class).fail(claim.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null)); return true; }
                catch (BusinessException conflict) { assertEquals("TASK_OWNERSHIP_INVALID", conflict.getErrorCode().getCode()); return false; }
            });
            go.countDown();
            boolean didComplete = completed.get(10, TimeUnit.SECONDS);
            assertNotEquals(didComplete, failed.get(10, TimeUnit.SECONDS));
            assertEquals(didComplete ? 1 : 0, repository(RenderOutputRepository.class).count());
            assertEquals(didComplete ? TaskStatus.COMPLETED : TaskStatus.PENDING,
                    repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getStatus());
        }
    }

    @Test
    void retryScheduleSurvivesRestartAndFailedTransactionRollsBackBudgetAndAttempt() {
        pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        var failure = new FailAttemptRequest("RENDER_ERROR", null);
        assertThrows(IllegalStateException.class, () -> transaction(em -> {
            repository(TaskFailureService.class).fail(claim.attemptId(), workerId, failure);
            throw new IllegalStateException("커밋 전 실패");
        }));
        assertEquals(0, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getRetryCount());
        assertEquals(AttemptStatus.ASSIGNED, repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getStatus());
        repository(TaskFailureService.class).fail(claim.attemptId(), workerId, failure);
        Instant ready = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getRetryAvailableAt();
        context.close();
        context = openContext();
        Task persisted = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
        assertEquals(ready.truncatedTo(ChronoUnit.MICROS), persisted.getRetryAvailableAt());
        assertEquals(1, persisted.getRetryCount());
        repository(TaskFailureService.class).fail(claim.attemptId(), workerId, failure);
        assertEquals(1, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getRetryCount());
    }
    @Test
    void retryBudgetBackoffAndNewRoundSurviveRestartWhilePreservingSuccessfulOutput() throws Exception {
        Job job = pendingJob(1, 2);
        long workerId = readyWorker();
        TaskAssignmentService assignment = repository(TaskAssignmentService.class);
        ClaimTaskResponse success = assignment.claim(workerId).orElseThrow();
        assignment.start(success.attemptId(), workerId);
        byte[] bytes = png();
        repository(OutputService.class).upload(success.attemptId(), workerId, new ByteArrayInputStream(bytes));
        repository(OutputService.class).complete(success.attemptId(), workerId, new CompleteOutputRequest("PNG"));
        RenderOutput originalOutput = repository(RenderOutputRepository.class).findByTaskId(success.taskId()).orElseThrow();
        ClaimTaskResponse lastFailure = null;
        for (int execution = 1; execution <= 4; execution++) {
            repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
            ClaimTaskResponse claim = assignment.claim(workerId).orElseThrow();
            lastFailure = claim;
            var failure = new FailAttemptRequest("RENDER_ERROR", "일시적 렌더 오류");
            repository(TaskFailureService.class).fail(claim.attemptId(), workerId, failure);
            repository(TaskFailureService.class).fail(claim.attemptId(), workerId, failure);
            Task task = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
            assertEquals(Math.min(execution, 3), task.getRetryCount());
            if (execution < 4) {
                assertEquals(TaskStatus.PENDING, task.getStatus());
                repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
                assertTrue(assignment.claim(workerId).isEmpty());
                context.getBean(JdbcTemplate.class).update("UPDATE task SET retry_available_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?", claim.taskId());
            } else assertEquals(TaskStatus.FAILED, task.getStatus());
        }
        assertEquals(JobStatus.PARTIALLY_COMPLETED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        long staleAttemptId = lastFailure.attemptId();
        context.close();
        context = openContext();
        repository(TaskFailureService.class).retry(job.getId());
        assertThrows(BusinessException.class, () -> repository(TaskFailureService.class).retry(job.getId()));
        Task retried = repository(TaskRepository.class).findById(lastFailure.taskId()).orElseThrow();
        assertEquals(2, retried.getExecutionRound());
        assertEquals(0, retried.getRetryCount());
        assertEquals(JobStatus.RUNNING, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertThrows(BusinessException.class, () -> repository(TaskFailureService.class).fail(staleAttemptId, workerId,
                new FailAttemptRequest("RENDER_ERROR", "오래된 보고")));
        repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        ClaimTaskResponse retry = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        TaskAttempt nextAttempt = repository(TaskAttemptRepository.class).findById(retry.attemptId()).orElseThrow();
        assertEquals(2, nextAttempt.getExecutionRound());
        assertEquals(5, nextAttempt.getAttemptNumber());
        repository(TaskAssignmentService.class).start(retry.attemptId(), workerId);
        repository(OutputService.class).upload(retry.attemptId(), workerId, new ByteArrayInputStream(bytes));
        repository(OutputService.class).complete(retry.attemptId(), workerId, new CompleteOutputRequest("PNG"));
        assertEquals(JobStatus.COMPLETED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertEquals(6, repository(TaskAttemptRepository.class).count());
        assertEquals(originalOutput.getId(), repository(RenderOutputRepository.class).findByTaskId(success.taskId()).orElseThrow().getId());
        assertArrayEquals(bytes, Files.readAllBytes(storage.resolve("outputs").resolve(originalOutput.getStoragePath())));
    }

    @Test
    void waitingRetryDoesNotBlockOtherFramesAndReadyBoundaryIsInclusive() {
        Job job = pendingJob(1, 2);
        long workerId = readyWorker();
        ClaimTaskResponse first = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskFailureService.class).fail(first.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null));
        repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        ClaimTaskResponse second = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        assertEquals(2, second.frameNumber());
        repository(TaskFailureService.class).fail(second.attemptId(), workerId, new FailAttemptRequest("ASSET_MISSING", null));
        TaskRepository tasks = repository(TaskRepository.class);
        Instant readyAt = tasks.findById(first.taskId()).orElseThrow().getRetryAvailableAt();
        assertTrue(tasks.findReadyTasks(job.getId(), TaskStatus.PENDING, readyAt.minusNanos(1000), PageRequest.of(0, 1)).isEmpty());
        assertEquals(first.taskId(), tasks.findReadyTasks(job.getId(), TaskStatus.PENDING, readyAt, PageRequest.of(0, 1)).getFirst().getId());
    }

    @Test
    void concurrentPermanentFailureReportsAndManualRetriesCreateOneRound() throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<?>> requests = new ArrayList<>();
            for (int i = 0; i < 2; i++) requests.add(executor.submit(() -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                repository(TaskFailureService.class).fail(claim.attemptId(), workerId, new FailAttemptRequest("ASSET_MISSING", null));
                return null;
            }));
            go.countDown();
            for (Future<?> request : requests) request.get(10, TimeUnit.SECONDS);
            assertEquals(JobStatus.FAILED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
            List<Future<Boolean>> retries = new ArrayList<>();
            for (int i = 0; i < 2; i++) retries.add(executor.submit(() -> {
                try { repository(TaskFailureService.class).retry(job.getId()); return true; }
                catch (BusinessException conflict) { assertEquals("JOB_RETRY_NOT_ALLOWED", conflict.getErrorCode().getCode()); return false; }
            }));
            int accepted = 0;
            for (Future<Boolean> request : retries) if (request.get(10, TimeUnit.SECONDS)) accepted++;
            assertEquals(1, accepted);
        }
        Task task = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
        assertEquals(2, task.getExecutionRound());
        assertEquals(0, task.getRetryCount());
        assertEquals(1, repository(TaskAttemptRepository.class).count());
    }
    @Test
    void cancellationPreservesSuccessCancelsRetryWaitAndRequiresExpiredAttemptAcknowledgement() throws Exception {
        Job job = pendingJob(1, 2, 3, 4);
        long workerId = readyWorker();
        TaskAssignmentService assignment = repository(TaskAssignmentService.class);
        TaskCancellationService cancellation = repository(TaskCancellationService.class);
        ClaimTaskResponse success = assignment.claim(workerId).orElseThrow();
        assignment.start(success.attemptId(), workerId);
        byte[] bytes = png();
        repository(OutputService.class).upload(success.attemptId(), workerId, new ByteArrayInputStream(bytes));
        repository(OutputService.class).complete(success.attemptId(), workerId, new CompleteOutputRequest("PNG"));
        repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        ClaimTaskResponse retry = assignment.claim(workerId).orElseThrow();
        repository(TaskFailureService.class).fail(retry.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null));
        repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        ClaimTaskResponse active = assignment.claim(workerId).orElseThrow();
        assignment.start(active.attemptId(), workerId);
        cancellation.cancel(job.getId());
        cancellation.cancel(job.getId());
        assertEquals(JobStatus.CANCELLING, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        Task cancelledRetry = repository(TaskRepository.class).findById(retry.taskId()).orElseThrow();
        assertEquals(TaskStatus.CANCELLED, cancelledRetry.getStatus());
        assertNull(cancelledRetry.getRetryAvailableAt());
        assertEquals(1, cancelledRetry.getRetryCount());
        assertEquals(AttemptStatus.FAILED, repository(TaskAttemptRepository.class).findById(retry.attemptId()).orElseThrow().getStatus());
        assertTrue(assignment.claim(readyWorker()).isEmpty());
        assertThrows(BusinessException.class, () -> cancellation.confirm(active.attemptId(), readyWorker()));
        assertThrows(BusinessException.class, () -> cancellation.confirm(success.attemptId(), workerId));
        assertThrows(BusinessException.class, () -> repository(TaskFailureService.class).fail(active.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null)));
        context.getBean(JdbcTemplate.class).update("UPDATE task_attempt SET lease_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?", active.attemptId());
        TaskAttempt expired = repository(TaskAttemptRepository.class).findById(active.attemptId()).orElseThrow();
        var heartbeat = repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of(active.attemptId())));
        assertEquals(List.of(active.attemptId()), heartbeat.cancelAttemptIds());
        assertEquals(List.of(active.attemptId()), heartbeat.rejectedAttemptIds());
        assertTrue(heartbeat.renewedLeases().isEmpty());
        var idleHeartbeat = repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(List.of(active.attemptId()), idleHeartbeat.cancelAttemptIds());
        cancellation.confirm(active.attemptId(), workerId);
        Instant finished = repository(TaskAttemptRepository.class).findById(active.attemptId()).orElseThrow().getFinishedAt();
        cancellation.confirm(active.attemptId(), workerId);
        cancellation.cancel(job.getId());
        assertEquals(finished, repository(TaskAttemptRepository.class).findById(active.attemptId()).orElseThrow().getFinishedAt());
        assertEquals(expired.getLeaseExpiresAt(), repository(TaskAttemptRepository.class).findById(active.attemptId()).orElseThrow().getLeaseExpiresAt());
        assertEquals(JobStatus.CANCELLED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        RenderOutput output = repository(RenderOutputRepository.class).findByTaskId(success.taskId()).orElseThrow();
        assertArrayEquals(bytes, Files.readAllBytes(storage.resolve("outputs").resolve(output.getStoragePath())));
    }

    @Test
    void pendingJobCancelsImmediatelyAndRepeatedRequestsKeepFinishTime() {
        Job job = pendingJob(1, 2);
        repository(TaskCancellationService.class).cancel(job.getId());
        Job cancelled = repository(JobRepository.class).findById(job.getId()).orElseThrow();
        assertEquals(JobStatus.CANCELLED, cancelled.getStatus());
        assertNotNull(cancelled.getFinishedAt());
        repository(TaskCancellationService.class).cancel(job.getId());
        assertEquals(cancelled.getFinishedAt(), repository(JobRepository.class).findById(job.getId()).orElseThrow().getFinishedAt());
        assertTrue(repository(TaskAssignmentService.class).claim(readyWorker()).isEmpty());
        assertEquals(0, repository(TaskAttemptRepository.class).count());
    }

    @Test
    void pendingCancellationAndConcurrentClaimsNeverLeaveAssignableTasks() throws Exception {
        Job job = pendingJob(1, 2);
        long workerId = readyWorker();
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Optional<ClaimTaskResponse>> claimed = executor.submit(() -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                return repository(TaskAssignmentService.class).claim(workerId);
            });
            Future<?> cancelled = executor.submit(() -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                repository(TaskCancellationService.class).cancel(job.getId());
                return null;
            });
            go.countDown();
            Optional<ClaimTaskResponse> claim = claimed.get(10, TimeUnit.SECONDS);
            cancelled.get(10, TimeUnit.SECONDS);
            assertTrue(repository(TaskAssignmentService.class).claim(readyWorker()).isEmpty());
            if (claim.isPresent()) {
                assertEquals(JobStatus.CANCELLING, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
                repository(TaskCancellationService.class).confirm(claim.get().attemptId(), workerId);
            }
            assertEquals(JobStatus.CANCELLED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
            assertEquals(2, repository(TaskRepository.class).findByJobIdAndStatus(job.getId(), TaskStatus.CANCELLED).size());
        }
    }

    @Test
    void cancellationSerializesWithCompletionFailureAndHeartbeat() throws Exception {
        for (String operation : List.of("complete", "fail", "heartbeat")) {
            clearFixtures();
            Job job = pendingJob(1, 2);
            long workerId = readyWorker();
            ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
            repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
            repository(OutputService.class).upload(claim.attemptId(), workerId, new ByteArrayInputStream(png()));
            CountDownLatch go = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                Future<?> cancellation = executor.submit(() -> {
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                    repository(TaskCancellationService.class).cancel(job.getId());
                    return null;
                });
                Future<Boolean> competing = executor.submit(() -> {
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                    try {
                        switch (operation) {
                            case "complete" -> repository(OutputService.class).complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG"));
                            case "fail" -> repository(TaskFailureService.class).fail(claim.attemptId(), workerId, new FailAttemptRequest("RENDER_ERROR", null));
                            case "heartbeat" -> repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of(claim.attemptId())));
                            default -> throw new IllegalStateException("알 수 없는 경합 테스트입니다.");
                        }
                        return true;
                    } catch (BusinessException conflict) {
                        assertEquals("TASK_OWNERSHIP_INVALID", conflict.getErrorCode().getCode());
                        return false;
                    }
                });
                go.countDown();
                cancellation.get(10, TimeUnit.SECONDS);
                boolean accepted = competing.get(10, TimeUnit.SECONDS);
                Task current = repository(TaskRepository.class).findById(claim.taskId()).orElseThrow();
                if (current.getStatus() == TaskStatus.RUNNING) {
                    var heartbeat = repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of(claim.attemptId())));
                    assertEquals(List.of(claim.attemptId()), heartbeat.cancelAttemptIds());
                    repository(TaskCancellationService.class).confirm(claim.attemptId(), workerId);
                }
                assertEquals(JobStatus.CANCELLED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
                assertTrue(repository(TaskAssignmentService.class).claim(readyWorker()).isEmpty());
                assertEquals(operation.equals("complete") && accepted ? 1 : 0, repository(RenderOutputRepository.class).count());
                if (operation.equals("fail") && accepted) {
                    assertEquals(1, current.getRetryCount());
                    assertEquals(TaskStatus.CANCELLED, current.getStatus());
                    assertNull(current.getRetryAvailableAt());
                }
            }
        }
    }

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
                                Map.entry("rendergrid.worker.api-token", "integration-token"),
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

    private static byte[] png() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB), "png", bytes);
        return bytes.toByteArray();
    }

    @Test
    void outputSurvivesRestartAndDuplicateCompletionAfterLeaseExpiryWithoutOverwriting() throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        OutputService service = repository(OutputService.class);
        assertThrows(BusinessException.class, () -> service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")));
        byte[] png = png();
        service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(png));
        assertEquals(0, repository(RenderOutputRepository.class).count());
        assertEquals(TaskStatus.RUNNING, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getStatus());
        assertThrows(BusinessException.class, () -> service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("EXR")));
        service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG"));
        RenderOutput output = repository(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow();
        assertEquals(JobStatus.COMPLETED, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertEquals(AttemptStatus.COMPLETED, repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getStatus());
        context.getBean(JdbcTemplate.class).update("UPDATE task_attempt SET lease_expires_at = ? WHERE id = ?", Timestamp.from(NOW), claim.attemptId());
        context.close();
        context = openContext();
        OutputService restarted = repository(OutputService.class);
        restarted.upload(claim.attemptId(), workerId, new ByteArrayInputStream(png));
        restarted.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG"));
        assertEquals(output.getId(), repository(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow().getId());
        assertEquals(1, repository(RenderOutputRepository.class).count());
        assertArrayEquals(png, Files.readAllBytes(storage.resolve("outputs").resolve(output.getStoragePath())));
        assertThrows(BusinessException.class, () -> restarted.complete(claim.attemptId(), workerId + 1, new CompleteOutputRequest("PNG")));
        repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(WorkerStatus.IDLE, repository(WorkerService.class).getWorker(workerId).status());
    }

    @Test
    void concurrentUploadAndCompletionRegisterOnlyOneImmutableOutput() throws Exception {
        pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        byte[] png = png();
        OutputService service = repository(OutputService.class);
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<?>> results = new ArrayList<>();
            for (int index = 0; index < 2; index++) results.add(executor.submit(() -> {
                assertTrue(go.await(5, TimeUnit.SECONDS));
                service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(png));
                service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG"));
                return null;
            }));
            go.countDown();
            for (Future<?> result : results) result.get(10, TimeUnit.SECONDS);
        }
        assertEquals(1, repository(RenderOutputRepository.class).count());
        BufferedImage different = new BufferedImage(3, 4, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(different, "png", bytes);
        assertEquals("OUTPUT_CONFLICT", assertThrows(BusinessException.class,
                () -> service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(bytes.toByteArray()))).getErrorCode().getCode());
        assertArrayEquals(png, Files.readAllBytes(repository(OutputStorage.class).file(claim.attemptId())));
        Files.delete(repository(OutputStorage.class).file(claim.attemptId()));
        assertThrows(IOException.class, () -> service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(png)));
        assertThrows(IOException.class, () -> service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")));
        assertFalse(Files.exists(repository(OutputStorage.class).file(claim.attemptId())));
    }

    @Test
    void leaseExpiryDuringStoredFileInspectionRollsBackCompletionAndKeepsPrivateOriginal() throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        byte[] original = png();
        repository(OutputService.class).upload(claim.attemptId(), workerId, new ByteArrayInputStream(original));
        Instant beforeExpiry = repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow()
                .getLeaseExpiresAt().minusSeconds(1);
        AtomicReference<Instant> serverTime = new AtomicReference<>(beforeExpiry);
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> serverTime.get());
        OutputValidator outputValidator = spy(new OutputValidator());
        doAnswer(invocation -> {
            String format = (String) invocation.callRealMethod();
            // 실제 디스크 검사 도중 만료 경계에 도달한 상황을 재현한다.
            serverTime.set(beforeExpiry.plusSeconds(1));
            return format;
        }).when(outputValidator).validate(any());
        OutputStorage outputStorage = new OutputStorage(repository(RenderGridProperties.class), outputValidator);
        OutputService outputService = new OutputService(repository(JobRepository.class), repository(TaskRepository.class),
                repository(TaskAttemptRepository.class), repository(RenderOutputRepository.class), repository(JobService.class),
                outputStorage, clock, repository(PlatformTransactionManager.class));
        BusinessException failure = assertThrows(BusinessException.class, () -> transaction(em -> {
            try { return outputService.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")); }
            catch (IOException storageFailure) { throw new UncheckedIOException(storageFailure); }
        }));
        assertEquals("TASK_OWNERSHIP_INVALID", failure.getErrorCode().getCode());
        assertEquals(0, repository(RenderOutputRepository.class).count());
        assertEquals(TaskStatus.RUNNING, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getStatus());
        assertEquals(AttemptStatus.RUNNING, repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getStatus());
        assertEquals(JobStatus.RUNNING, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertArrayEquals(original, Files.readAllBytes(outputStorage.file(claim.attemptId())));
    }

    @Test
    void databaseCommitFailureRollsBackCompletionButKeepsFileForRetry() throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        OutputService service = repository(OutputService.class);
        byte[] png = png();
        service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(png));
        IllegalStateException commitFailure = new IllegalStateException("커밋 실패 주입");
        assertSame(commitFailure, assertThrows(IllegalStateException.class, () -> transaction(em -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) { throw commitFailure; }
            });
            try { service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")); }
            catch (IOException failure) { throw new IllegalStateException("결과 파일을 읽을 수 없습니다.", failure); }
            return null;
        })));
        assertEquals(0, repository(RenderOutputRepository.class).count());
        assertEquals(TaskStatus.RUNNING, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getStatus());
        assertEquals(AttemptStatus.RUNNING, repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getStatus());
        assertEquals(JobStatus.RUNNING, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertArrayEquals(png, Files.readAllBytes(repository(OutputStorage.class).file(claim.attemptId())));
        service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG"));
        assertEquals(1, repository(RenderOutputRepository.class).count());
    }

    @Test
    void rejectsInvalidFilesExpiredRevokedAndCancellingAttemptsWithoutCompletion() throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        OutputService service = repository(OutputService.class);
        for (byte[] data : new byte[][]{new byte[0], new byte[]{1, 2, 3}, Arrays.copyOf(png(), 20)}) {
            assertThrows(BusinessException.class, () -> service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(data)));
        }
        service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(png()));
        JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
        jdbc.update("UPDATE task_attempt SET lease_expires_at = ? WHERE id = ?", Timestamp.from(NOW), claim.attemptId());
        assertThrows(BusinessException.class, () -> service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")));
        jdbc.update("UPDATE task_attempt SET lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '1 hour' WHERE id = ?", claim.attemptId());
        jdbc.update("UPDATE task SET current_attempt_id = NULL WHERE id = ?", claim.taskId());
        assertThrows(BusinessException.class, () -> service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")));
        jdbc.update("UPDATE task SET current_attempt_id = ? WHERE id = ?", claim.attemptId(), claim.taskId());
        jdbc.update("UPDATE job SET status = 'CANCELLING' WHERE id = ?", job.getId());
        assertThrows(BusinessException.class, () -> service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")));
        assertEquals(0, repository(RenderOutputRepository.class).count());
        assertEquals(TaskStatus.RUNNING, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getStatus());
    }

    @Test
    void olderAttemptCannotChangeReplacementResult() throws Exception {
        pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        OutputService service = repository(OutputService.class);
        byte[] png = png();
        service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(png));
        long nextId = transaction(em -> {
            TaskAttempt next = repository(TaskAttemptRepository.class).save(new TaskAttempt(claim.taskId(), workerId,
                    1, 2, AttemptStatus.RUNNING, Instant.now().plusSeconds(60), NOW, NOW, null, null, null));
            repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().referenceAttempt(next);
            return next.getId();
        });
        service.upload(nextId, workerId, new ByteArrayInputStream(png));
        service.complete(nextId, workerId, new CompleteOutputRequest("PNG"));
        assertThrows(BusinessException.class, () -> service.upload(claim.attemptId(), workerId, new ByteArrayInputStream(png)));
        assertThrows(BusinessException.class, () -> service.complete(claim.attemptId(), workerId, new CompleteOutputRequest("PNG")));
        assertEquals(nextId, repository(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow().getAttemptId());
        assertArrayEquals(png, Files.readAllBytes(repository(OutputStorage.class).file(nextId)));
        assertEquals(TaskStatus.COMPLETED, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getStatus());
    }

    @Test
    void ownershipIsRecheckedAfterStreamingWithoutHoldingJobLock() throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        OutputService service = repository(OutputService.class);
        byte[] png = png();
        CountDownLatch copying = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<?> upload = executor.submit(() -> {
                assertThrows(BusinessException.class, () -> service.upload(claim.attemptId(), workerId, new InputStream() {
                    final ByteArrayInputStream input = new ByteArrayInputStream(png);
                    @Override public int read() { return input.read(); }
                    @Override public int read(byte[] bytes, int offset, int length) {
                        copying.countDown();
                        try { assertTrue(cancelled.await(5, TimeUnit.SECONDS)); }
                        catch (InterruptedException failure) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("업로드 대기가 중단되었습니다.", failure);
                        }
                        return input.read(bytes, offset, length);
                    }
                }));
            });
            assertTrue(copying.await(5, TimeUnit.SECONDS));
            try {
                repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of(claim.attemptId())));
                transaction(em -> {
                    repository(JobRepository.class).findByIdForUpdate(job.getId()).orElseThrow();
                    em.createNativeQuery("UPDATE job SET status = 'CANCELLING' WHERE id = :id").setParameter("id", job.getId()).executeUpdate();
                    return null;
                });
            } finally { cancelled.countDown(); }
            upload.get(10, TimeUnit.SECONDS);
        }
        assertFalse(Files.exists(repository(OutputStorage.class).file(claim.attemptId())));
        assertEquals(0, repository(RenderOutputRepository.class).count());
    }

    @Test
    void executionReportPersistsAcrossRestartWithoutFinalizingTask() throws Exception {
        pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        repository(TaskAssignmentService.class).start(claim.attemptId(), workerId);
        var report = new ExecutionReportRequest(120L, 0, null, null);
        AttemptExecutionService service = repository(AttemptExecutionService.class);
        byte[] log = new byte[]{1, 2, 3};
        service.storeLog(claim.attemptId(), workerId, new ByteArrayInputStream(log));
        service.report(claim.attemptId(), workerId, report);
        context.close();
        context = openContext();
        repository(AttemptExecutionService.class).report(claim.attemptId(), workerId, report);
        TaskAttempt attempt = repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow();
        assertEquals(120L, attempt.getExecutionDurationMillis());
        assertEquals(0, attempt.getProcessExitCode());
        assertNotNull(attempt.getExecutionReportedAt());
        assertEquals(AttemptStatus.RUNNING, attempt.getStatus());
        assertEquals(TaskStatus.RUNNING, repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getStatus());
        assertArrayEquals(log, Files.readAllBytes(storage.resolve("outputs/attempt-logs/" + claim.attemptId() + ".log")));
        assertTrue(repository(TaskAssignmentService.class).claim(workerId).isEmpty());
    }

    @Test
    void concurrentDuplicateExecutionReportsAndLogsRemainSingleAndImmutable() throws Exception {
        pendingJob(1);
        long workerId = readyWorker();
        ClaimTaskResponse claim = repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        var report = new ExecutionReportRequest(12L, null, "BLENDER_START_FAILED", "실행 파일을 열 수 없습니다.");
        AttemptExecutionService service = repository(AttemptExecutionService.class);
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(executor.submit(() -> {
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                    service.storeLog(claim.attemptId(), workerId, new ByteArrayInputStream(new byte[]{1, 2}));
                    service.report(claim.attemptId(), workerId, report);
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> result : results) result.get(10, TimeUnit.SECONDS);
        }
        assertThrows(BusinessException.class, () -> service.report(claim.attemptId(), workerId,
                new ExecutionReportRequest(13L, 0, null, null)));
        assertThrows(BusinessException.class, () -> service.storeLog(claim.attemptId(), workerId, new ByteArrayInputStream(new byte[]{3})));
        assertEquals(12L, repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getExecutionDurationMillis());
        assertArrayEquals(new byte[]{1, 2}, Files.readAllBytes(storage.resolve("outputs/attempt-logs/" + claim.attemptId() + ".log")));
    }

    @Test
    void claimsInJobAndFrameOrderAndStartsIdempotentlyWithoutRenewingLease() {
        Job first = pendingJob(10, -2);
        pendingJob(-10);
        long workerId = readyWorker();
        TaskAssignmentService taskAssignmentService = repository(TaskAssignmentService.class);
        ClaimTaskResponse claimed = taskAssignmentService.claim(workerId).orElseThrow();
        assertEquals(-2, claimed.frameNumber());
        assertEquals(first.getProjectId(), claimed.projectId());
        assertEquals("CYCLES", claimed.renderEngine());
        assertEquals("CPU", claimed.device());
        Task task = repository(TaskRepository.class).findById(claimed.taskId()).orElseThrow();
        assertEquals(TaskStatus.RUNNING, task.getStatus());
        assertEquals(claimed.attemptId(), task.getCurrentAttemptId());
        TaskAttempt assigned = repository(TaskAttemptRepository.class).findById(claimed.attemptId()).orElseThrow();
        assertEquals(AttemptStatus.ASSIGNED, assigned.getStatus());
        assertNull(assigned.getStartedAt());
        assertEquals(1, assigned.getAttemptNumber());
        assertEquals(1, assigned.getExecutionRound());
        assertEquals(assigned.getAssignedAt().plusSeconds(60), assigned.getLeaseExpiresAt());
        assertEquals(JobStatus.RUNNING, repository(JobRepository.class).findById(first.getId()).orElseThrow().getStatus());
        assertEquals(WorkerStatus.BUSY, repository(WorkerService.class).getWorker(workerId).status());
        assertTrue(taskAssignmentService.claim(workerId).isEmpty());
        taskAssignmentService.start(claimed.attemptId(), workerId);
        TaskAttempt started = repository(TaskAttemptRepository.class).findById(claimed.attemptId()).orElseThrow();
        taskAssignmentService.start(claimed.attemptId(), workerId);
        TaskAttempt repeated = repository(TaskAttemptRepository.class).findById(claimed.attemptId()).orElseThrow();
        assertEquals(AttemptStatus.RUNNING, repeated.getStatus());
        assertNotNull(repeated.getStartedAt());
        assertEquals(started.getStartedAt(), repeated.getStartedAt());
        assertEquals(assigned.getLeaseExpiresAt(), repeated.getLeaseExpiresAt());
        assertEquals(10, taskAssignmentService.claim(readyWorker()).orElseThrow().frameNumber());
        assertEquals(-10, taskAssignmentService.claim(readyWorker()).orElseThrow().frameNumber());
        assertTrue(taskAssignmentService.claim(readyWorker()).isEmpty());
    }

    private static List<Optional<ClaimTaskResponse>> concurrentClaims(long firstWorkerId, long secondWorkerId) throws Exception {
        TaskAssignmentService taskAssignmentService = repository(TaskAssignmentService.class);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<Optional<ClaimTaskResponse>>> results = new ArrayList<>();
            for (long workerId : new long[]{firstWorkerId, secondWorkerId}) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                    return taskAssignmentService.claim(workerId);
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            return List.of(results.get(0).get(10, TimeUnit.SECONDS), results.get(1).get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void twoWorkersCannotOwnSameTask() throws Exception {
        pendingJob(1);
        var claims = concurrentClaims(readyWorker(), readyWorker());
        assertEquals(1, claims.stream().filter(Optional::isPresent).count());
        assertEquals(1, repository(TaskAttemptRepository.class).count());
        ClaimTaskResponse claim = claims.stream().flatMap(Optional::stream).findFirst().orElseThrow();
        assertEquals(claim.attemptId(), repository(TaskRepository.class).findById(claim.taskId()).orElseThrow().getCurrentAttemptId());
    }

    @Test
    void sameWorkerCannotClaimTwoTasksEvenAcrossDifferentJobs() throws Exception {
        pendingJob(1);
        pendingJob(2);
        long workerId = readyWorker();
        assertEquals(1, concurrentClaims(workerId, workerId).stream().filter(Optional::isPresent).count());
        assertEquals(1, repository(TaskAttemptRepository.class).count());
    }

    @Test
    void concurrentWorkersCanClaimDistinctFrames() throws Exception {
        pendingJob(1, 2);
        var claims = concurrentClaims(readyWorker(), readyWorker());
        assertEquals(2, claims.stream().filter(Optional::isPresent).count());
        assertEquals(2, claims.stream().flatMap(Optional::stream).map(ClaimTaskResponse::taskId).distinct().count());
        assertEquals(2, repository(TaskAttemptRepository.class).count());
    }

    @Test
    void cancellationCommittedWhileClaimWaitsPreventsAssignment() throws Exception {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<?>[] claim = new Future<?>[1];
            transaction(em -> {
                repository(JobRepository.class).findByIdForUpdate(job.getId()).orElseThrow();
                CountDownLatch started = new CountDownLatch(1);
                claim[0] = executor.submit(() -> {
                    started.countDown();
                    return repository(TaskAssignmentService.class).claim(workerId);
                });
                try {
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                    assertThrows(TimeoutException.class, () -> claim[0].get(200, TimeUnit.MILLISECONDS));
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("테스트 대기가 중단되었습니다.", failure);
                }
                em.createNativeQuery("UPDATE job SET status = 'CANCELLING' WHERE id = :id").setParameter("id", job.getId()).executeUpdate();
                return null;
            });
            assertEquals(Optional.empty(), claim[0].get(10, TimeUnit.SECONDS));
        }
        assertEquals(0, repository(TaskAttemptRepository.class).count());
    }

    @Test
    void blocksUnreportedAndOccupiedSlotsAndCancelledJobs() {
        Job job = pendingJob(1);
        WorkerService workerService = repository(WorkerService.class);
        TaskAssignmentService taskAssignmentService = repository(TaskAssignmentService.class);
        long workerId = workerService.register(new RegisterWorkerRequest("new", null, null));
        assertTrue(taskAssignmentService.claim(workerId).isEmpty());
        workerService.heartbeat(workerId, new HeartbeatRequest(0, null, null, List.of()));
        assertTrue(taskAssignmentService.claim(workerId).isEmpty());
        workerService.heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        for (String status : List.of("CANCELLING", "CANCELLED", "COMPLETED", "FAILED", "PARTIALLY_COMPLETED")) {
            context.getBean(JdbcTemplate.class).update("UPDATE job SET status = ? WHERE id = ?", status, job.getId());
            assertTrue(taskAssignmentService.claim(workerId).isEmpty(), status);
        }
        assertEquals(0, repository(TaskAttemptRepository.class).count());
        var failure = assertThrows(BusinessException.class, () -> taskAssignmentService.claim(Long.MAX_VALUE));
        assertEquals("WORKER_NOT_FOUND", failure.getErrorCode().getCode());
    }

    @Test
    void expiredCurrentAttemptStillBlocksAdditionalClaimsDespiteIdleSlotReport() {
        pendingJob(1, 2);
        long workerId = readyWorker();
        TaskAssignmentService taskAssignmentService = repository(TaskAssignmentService.class);
        var claim = taskAssignmentService.claim(workerId).orElseThrow();
        JdbcTemplate sql = context.getBean(JdbcTemplate.class);
        sql.update("UPDATE task_attempt SET lease_expires_at = CURRENT_TIMESTAMP WHERE id = ?", claim.attemptId());
        repository(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(0, repository(WorkerRepository.class).findById(workerId).orElseThrow().getAvailableSlots());
        // 슬롯 보고가 뒤늦게 덮어써져도 서버의 현재 활성 Attempt 검증으로 추가 할당을 막는다.
        sql.update("UPDATE worker SET available_slots = 1, status = 'IDLE' WHERE id = ?", workerId);
        assertTrue(taskAssignmentService.claim(workerId).isEmpty());
        assertEquals(1, repository(TaskAttemptRepository.class).count());
    }

    @Test
    void rejectsForeignExpiredRevokedFinishedAndCancellingStartWithoutMutatingState() {
        for (String scenario : List.of("foreign", "expired", "revoked", "finished", "task-finished", "cancelling", "missing")) {
            clearFixtures();
            Job job = pendingJob(1);
            long workerId = readyWorker();
            TaskAssignmentService taskAssignmentService = repository(TaskAssignmentService.class);
            var claim = taskAssignmentService.claim(workerId).orElseThrow();
            JdbcTemplate sql = context.getBean(JdbcTemplate.class);
            switch (scenario) {
                case "expired" -> sql.update("UPDATE task_attempt SET lease_expires_at = CURRENT_TIMESTAMP WHERE id = ?", claim.attemptId());
                case "revoked" -> sql.update("UPDATE task SET current_attempt_id = NULL WHERE id = ?", claim.taskId());
                case "finished" -> sql.update("UPDATE task_attempt SET status = 'FAILED' WHERE id = ?", claim.attemptId());
                case "task-finished" -> sql.update("UPDATE task SET status = 'FAILED' WHERE id = ?", claim.taskId());
                case "cancelling" -> sql.update("UPDATE job SET status = 'CANCELLING' WHERE id = ?", job.getId());
            }
            long requestedWorkerId = scenario.equals("foreign") ? readyWorker() : workerId;
            long requestedAttemptId = scenario.equals("missing") ? Long.MAX_VALUE : claim.attemptId();
            var failure = assertThrows(BusinessException.class, () -> taskAssignmentService.start(requestedAttemptId, requestedWorkerId), scenario);
            assertEquals("TASK_OWNERSHIP_INVALID", failure.getErrorCode().getCode());
            assertNull(repository(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getStartedAt());
        }
    }

    @Test
    void assignmentRollsBackAtomicallyAndUsesCumulativeAttemptNumber() {
        Job job = pendingJob(1);
        long workerId = readyWorker();
        Task task = repository(TaskRepository.class).findByJobId(job.getId(), PageRequest.of(0, 1)).getContent().getFirst();
        repository(TaskAttemptRepository.class).saveAndFlush(new TaskAttempt(task.getId(), workerId, 1, 4, AttemptStatus.FAILED,
                NOW, NOW, null, NOW, "RENDER_ERROR", "렌더링 실패"));
        context.getBean(JdbcTemplate.class).update("UPDATE task SET execution_round = 2 WHERE id = ?", task.getId());
        assertThrows(IllegalStateException.class, () -> transaction(em -> {
            repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
            throw new IllegalStateException("테스트용 트랜잭션 롤백");
        }));
        assertEquals(TaskStatus.PENDING, repository(TaskRepository.class).findById(task.getId()).orElseThrow().getStatus());
        assertNull(repository(TaskRepository.class).findById(task.getId()).orElseThrow().getCurrentAttemptId());
        assertEquals(JobStatus.PENDING, repository(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertEquals(1, repository(WorkerRepository.class).findById(workerId).orElseThrow().getAvailableSlots());
        assertEquals(1, repository(TaskAttemptRepository.class).count());
        repository(TaskAssignmentService.class).claim(workerId).orElseThrow();
        assertEquals(5, repository(TaskAttemptRepository.class).findCurrentActiveByWorkerId(workerId).getFirst().getAttemptNumber());
        assertEquals(2, repository(TaskAttemptRepository.class).findCurrentActiveByWorkerId(workerId).getFirst().getExecutionRound());
    }
}
