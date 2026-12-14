package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import org.mockito.ArgumentCaptor;
import java.util.UUID;
import java.util.Base64;
import java.util.HexFormat;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResultCandidateServiceTest {
    private RenderOutput s3Expected() {
        var transfer=new ResultTransfer(UUID.randomUUID(),20,30,1,source.getInputFingerprint(),ResultTransfer.Purpose.CANDIDATE,
                "bucket","key/"+UUID.randomUUID(),request.fileSize(),request.fileFormat(),request.sha256(),NOW);
        transfer.recordPutAuthorization("c".repeat(64),NOW.plusSeconds(60),NOW);
        transfer.recordAuthorizedPutVerification("exact-version",Base64.getEncoder().encodeToString(HexFormat.of().parseHex(request.sha256())),NOW);
        return RenderOutput.verifiedS3(transfer,NOW);
    }
    @Test void s3AdoptionUsesExistingStoppedSecretPolicyAndExactReplayWithoutDiskIo() {
        var output=s3Expected();
        assertEquals("ACCEPTED",resultCandidateService.adoptVerifiedS3(30,secret,request,output).status());
        assertEquals(AttemptStatus.EXPIRED,source.getStatus());assertEquals(NOW.minusSeconds(1),source.getLeaseExpiresAt());
        assertEquals(NOW,current.getStopRequestedAt());assertNull(current.getStopConfirmedAt());
        when(renderOutputRepository.findByTaskId(20L)).thenReturn(Optional.of(output));
        assertEquals("ACCEPTED",resultCandidateService.adoptVerifiedS3(30,secret,request,output).status());
        assertThrows(BusinessException.class,()->resultCandidateService.adoptVerifiedS3(30,secret,request,s3Expected()));
        assertEquals(NOW,output.getAdoptedAt());verifyNoInteractions(outputStorage);
        verify(jobService,times(1)).aggregateJobStatus(10L);
    }
    @Test void diskAdoptionKeepsItsVerifiedFilePathWithoutS3Proof() throws Exception {
        assertEquals("ACCEPTED",resultCandidateService.adopt(30,secret,request).status());
        var captor=ArgumentCaptor.forClass(RenderOutput.class);
        verify(renderOutputRepository).save(captor.capture());
        var output=captor.getValue();
        assertEquals(ResultStorageBackend.DISK,output.getStorageBackend());
        assertEquals("attempt-results/30/result",output.getStoragePath());
        assertEquals(request.sha256(),output.getSha256());
        assertNull(output.getResultTransferId());assertNull(output.getStorageVersionId());
        assertNull(output.getVerificationProof());assertNull(output.getStorageChecksumType());
        assertEquals(NOW,current.getStopRequestedAt());assertNull(current.getStopConfirmedAt());
    }
    private static final Instant NOW = Instant.parse("2026-11-06T00:00:00Z");
    @TempDir Path directory;
    JobRepository jobRepository = mock(JobRepository.class);
    TaskRepository taskRepository = mock(TaskRepository.class);
    TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
    RenderOutputRepository renderOutputRepository = mock(RenderOutputRepository.class);
    OutputStorage outputStorage = mock(OutputStorage.class);
    JobService jobService = mock(JobService.class);
    ResultCandidateService resultCandidateService = new ResultCandidateService(jobRepository, taskRepository,
            taskAttemptRepository, renderOutputRepository, outputStorage, jobService, Clock.fixed(NOW, ZoneOffset.UTC),
            mock(PlatformTransactionManager.class));
    Job job;
    Task task;
    TaskAttempt source;
    TaskAttempt current;
    String secret;
    ResultCandidateRequest request;

    @BeforeEach void prepare() throws Exception {
        job = new Job(1L, "scene.blend", "Scene", 1, 1, JobStatus.RUNNING, NOW, NOW, null);
        ReflectionTestUtils.setField(job, "id", 10L);
        task = new Task(10L, 1, TaskStatus.RUNNING, 1, 1, 31L, NOW, NOW);
        ReflectionTestUtils.setField(task, "id", 20L);
        source = attempt(30, 1, AttemptStatus.EXPIRED);
        current = attempt(31, 2, AttemptStatus.RUNNING);
        secret = RecoveryCredential.issue();
        source.initializeRecovery(RecoveryCredential.hash(secret), RecoveryCredential.fingerprint(job, task));
        source.recordPhysicalStop(NOW);
        request = new ResultCandidateRequest(source.getInputFingerprint(), 1, "PNG", 3, RecoveryCredential.hash("png"));
        when(taskAttemptRepository.findJobIds(List.of(30L))).thenReturn(List.of(10L));
        when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job));
        when(taskRepository.findById(20L)).thenReturn(Optional.of(task));
        when(taskAttemptRepository.findById(30L)).thenReturn(Optional.of(source));
        when(taskAttemptRepository.findById(31L)).thenReturn(Optional.of(current));
        when(taskAttemptRepository.findByTaskIdAndExecutionRound(20L, 1)).thenReturn(List.of(source, current));
        Path file = Files.writeString(directory.resolve("result"), "png");
        when(outputStorage.file(30L)).thenReturn(file);
        when(outputStorage.validate(file)).thenReturn("PNG");
        when(outputStorage.inspect(30L)).thenReturn(Optional.of(new OutputStorage.StoredOutput("attempt-results/30/result", "PNG", 3)));
    }

    private TaskAttempt attempt(long id, long workerId, AttemptStatus status) {
        TaskAttempt attempt = new TaskAttempt(20L, workerId, 1, (int) (id - 29), status,
                NOW.minusSeconds(1), NOW.minusSeconds(60), NOW.minusSeconds(50), null, null, null);
        ReflectionTestUtils.setField(attempt, "id", id);
        return attempt;
    }

    @Test void adoptsExpiredSourceWithoutRevivingItAndRequestsPhysicalStopOfReplacement() throws Exception {
        assertEquals("UPLOAD", resultCandidateService.check(30, secret, request).status());
        assertEquals("ACCEPTED", resultCandidateService.adopt(30, secret, request).status());
        assertEquals(TaskStatus.COMPLETED, task.getStatus());
        assertEquals(31L, task.getCurrentAttemptId());
        assertEquals(AttemptStatus.EXPIRED, source.getStatus());
        assertEquals(NOW.minusSeconds(1), source.getLeaseExpiresAt());
        assertEquals(AttemptStatus.EXPIRED, current.getStatus());
        assertEquals(NOW, current.getStopRequestedAt());
        assertNull(current.getStopConfirmedAt());
        assertEquals(1, task.getRetryCount());
        verify(renderOutputRepository).save(argThat(output -> output.getAttemptId() == 30 && output.getAdoptedAt().equals(NOW)));
        verify(jobService).aggregateJobStatus(10L);
    }

    @Test void invalidFileNeverStopsReplacementOrChangesTask() throws Exception {
        ResultCandidateRequest changed = new ResultCandidateRequest(source.getInputFingerprint(), 1, "PNG", 4, request.sha256());
        assertThrows(BusinessException.class, () -> resultCandidateService.adopt(30, secret, changed));
        assertEquals(TaskStatus.RUNNING, task.getStatus());
        assertEquals(AttemptStatus.RUNNING, current.getStatus());
        assertNull(current.getStopRequestedAt());
        verifyNoInteractions(jobService);
        verify(renderOutputRepository, never()).save(any());
    }

    @Test void confirmedNewResultWinsAndRepeatedOldCandidateCannotOverwriteIt() throws Exception {
        when(renderOutputRepository.findByTaskId(20L)).thenReturn(Optional.of(new RenderOutput(20L, 31L, "new", "PNG", 3, NOW)));
        assertEquals("ALREADY_COMPLETED", resultCandidateService.adopt(30, secret, request).status());
        verify(renderOutputRepository, never()).save(any());
        assertNull(current.getStopRequestedAt());
    }

    @Test void lostAdoptionResponseReturnsExistingSuccessWithoutAnotherTransition() throws Exception {
        resultCandidateService.adopt(30, secret, request);
        when(renderOutputRepository.findByTaskId(20L)).thenReturn(Optional.of(new RenderOutput(20L, 30L, "old", "PNG", 3, NOW)));
        assertEquals("ACCEPTED", resultCandidateService.adopt(30, secret, request).status());
        verify(renderOutputRepository, times(1)).save(any());
        verify(jobService, times(1)).aggregateJobStatus(10L);
    }

    @Test void cancellationAndManualExecutionRoundChangeAreExplicitDispositions() {
        job.requestCancellation();
        assertEquals("CANCELLED", resultCandidateService.check(30, secret, request).status());
        ReflectionTestUtils.setField(job, "status", JobStatus.RUNNING);
        ReflectionTestUtils.setField(task, "executionRound", 2);
        assertEquals("ROUND_CHANGED", resultCandidateService.check(30, secret, request).status());
        verifyNoInteractions(outputStorage, jobService);
    }

    @Test void mismatchedInputAndRecoveryCredentialNeverAuthorizeAnUpload() {
        var changed = new ResultCandidateRequest("0".repeat(64), 1, "PNG", 3, request.sha256());
        assertThrows(BusinessException.class, () -> resultCandidateService.check(30, secret, changed));
        assertThrows(BusinessException.class, () -> resultCandidateService.check(30, RecoveryCredential.issue(), request));
        assertFalse(source.toString().contains(secret));
        verifyNoInteractions(outputStorage, jobService);
    }

    @Test void stopConfirmationIsIndependentOfTaskStatusAndPreservesFirstTimestamp() {
        source.requestSupersededStop(NOW);
        // 실제 중단을 이미 보고한 원본은 새 요청도 즉시 확인되며 기존 만료 이력은 유지한다.
        assertEquals(NOW, source.getStopConfirmedAt());
        current.requestSupersededStop(NOW);
        current.confirmStop(NOW.plusSeconds(1));
        current.confirmStop(NOW.plusSeconds(2));
        assertEquals(NOW.plusSeconds(1), current.getStopConfirmedAt());
        assertEquals(AttemptStatus.EXPIRED, current.getStatus());
    }

    @Test void priorPhysicalStopCanConfirmLaterSupersededRequestWithoutAssumingLeaseMeansExit() {
        current.recordPhysicalStop(NOW.minusSeconds(1));
        current.requestSupersededStop(NOW);
        assertEquals(NOW, current.getStopConfirmedAt());
        assertFalse(current.isStopPending());
    }

    @Test void newlyRegisteredWorkerCanOnlyConfirmOldStopWithOriginalSecret() {
        resultCandidateService.confirmStopped(30, secret);
        assertEquals(NOW, source.getExecutionStoppedAt());
        assertEquals(AttemptStatus.EXPIRED, source.getStatus());
        assertEquals(NOW.minusSeconds(1), source.getLeaseExpiresAt());
        assertThrows(BusinessException.class, () -> resultCandidateService.confirmStopped(30, "invalid"));
    }

    @Test void removedTargetRequiresBothExactIdentifiersToBeAbsentAndNeverMasksCredentialFailure() {
        var removed = assertThrows(BusinessException.class, () -> resultCandidateService.confirmStopped(999, secret, 888L));
        assertEquals("RESULT_RECOVERY_TARGET_REMOVED", removed.getErrorCode().getCode());
        when(taskRepository.existsById(20L)).thenReturn(true);
        var ambiguous = assertThrows(BusinessException.class, () -> resultCandidateService.confirmStopped(999, secret, 20L));
        assertEquals("TASK_OWNERSHIP_INVALID", ambiguous.getErrorCode().getCode());
        var wrongSecret = assertThrows(BusinessException.class, () -> resultCandidateService.confirmStopped(30, RecoveryCredential.issue(), 20L));
        assertEquals("TASK_OWNERSHIP_INVALID", wrongSecret.getErrorCode().getCode());
        var mismatchedTask = assertThrows(BusinessException.class, () -> resultCandidateService.confirmStopped(30, secret, 888L));
        assertEquals("TASK_OWNERSHIP_INVALID", mismatchedTask.getErrorCode().getCode());
    }
}
