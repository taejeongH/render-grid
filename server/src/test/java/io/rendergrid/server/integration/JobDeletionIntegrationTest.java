package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import org.junit.jupiter.params.provider.CsvSource;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.output.service.ResultTransferFinalizeService;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.output.repository.PutReceiptRepository;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import io.rendergrid.server.domain.output.model.ResultLocator;
import io.rendergrid.server.domain.output.repository.MultipartReceiptRepository;
import tools.jackson.databind.json.JsonMapper;
import java.util.LinkedHashMap;
import java.sql.SQLException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import java.util.Base64;
import java.util.HexFormat;
import java.time.Instant;
import io.rendergrid.server.domain.job.service.JobDeletionStorage;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.job.dto.CreateJobRequest;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.output.controller.OutputQueryController;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.service.OutputPreviewCacheService;
import io.rendergrid.server.domain.output.service.OutputPreviewService;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("postgres")
class JobDeletionIntegrationTest {
    private static final Map<String,Object> OWNERSHIP_AUDIT=new LinkedHashMap<>();
    private static final JsonMapper AUDIT_JSON=JsonMapper.builder().build();
    private Map<String,Object> activeAudit;

    /** V20 상태는 모델 전이로만 만들며 logical plan 외 실제 S3 파일은 만들지 않는다. */
    private ResultTransfer normalMultipart(long attempt,String stage){
        long task=jdbc().queryForObject("SELECT task_id FROM task_attempt WHERE id=?",Long.class,attempt);Instant now=Instant.now();
        var transfer=new ResultTransfer(UUID.randomUUID(),task,attempt,1,"b".repeat(64),ResultTransfer.Purpose.NORMAL,"fixture-bucket","mp-owner/"+UUID.randomUUID(),6L*1024*1024,"EXR","a".repeat(64),now);
        if(!stage.equals("ISSUED_PUT")){
            var plan=new MultipartTransferRequest(new ResultTransferPutRequest(ResultTransfer.Purpose.NORMAL,"b".repeat(64),1,"EXR",6L*1024*1024,"a".repeat(64)),List.of(new MultipartTransferRequest.Part(1,5L*1024*1024,"c".repeat(64)),new MultipartTransferRequest.Part(2,1024L*1024,"d".repeat(64))));
            var manifest=new MultipartCompletionRequest(List.of(new MultipartCompletionRequest.Part(1,5L*1024*1024,"c".repeat(64),"one"),new MultipartCompletionRequest.Part(2,1024L*1024,"d".repeat(64),"two")));
            transfer.reserveMultipart(AUDIT_JSON.writeValueAsString(plan),"e".repeat(64),now.plusSeconds(30),now);
            if(stage.equals("HELD_UNKNOWN"))transfer.holdMultipart("{\"operation\":\"CREATE\",\"disposition\":\"UNKNOWN\"}",now);
            else if(!stage.equals("CREATING")){
                String upload="fixture-upload-"+transfer.getId();transfer.multipartCreated(upload,now);
                if(stage.equals("COMPLETING")||stage.equals("VERIFIED"))transfer.reserveMultipartOperation(ResultTransfer.MultipartOperation.COMPLETING,AUDIT_JSON.writeValueAsString(manifest),now);
                if(stage.equals("VERIFIED")){
                    var receipt=new LinkedHashMap<String,Object>();receipt.put("operation","COMPLETE");receipt.put("uploadId",upload);receipt.put("versionId","exact-mp-version");receipt.put("checksumType","COMPOSITE");receipt.put("checksum",MultipartEvidence.composite(plan));receipt.put("listParts",manifest.parts().stream().map(part->{var item=new LinkedHashMap<String,Object>();item.put("partNumber",part.partNumber());item.put("size",part.size());item.put("etag",part.etag());item.put("checksumSHA256",null);return item;}).toList());
                    transfer.completeMultipartEvidence("exact-mp-version",MultipartEvidence.composite(plan),AUDIT_JSON.writeValueAsString(receipt),now);MultipartEvidence.requireVerifiedNormalTransfer(transfer);
                }
            }
        }
        return context.getBean(ResultTransferRepository.class).saveAndFlush(transfer);
    }
    private Map<String,Object> beginAudit(String name,ResultTransfer transfer){
        var record=new LinkedHashMap<String,Object>();record.put("status","IN_PROGRESS");record.put("transferId",transfer.getId().toString());record.put("sourceBefore",jdbc().queryForObject("SELECT to_jsonb(r)::text FROM result_transfer r WHERE id=?",String.class,transfer.getId()));OWNERSHIP_AUDIT.put(name,record);activeAudit=record;return record;
    }
    @AfterEach void verifyStorageCalls() {
        var gateway = context.getBean(S3PutGateway.class);
        verifyNoMoreInteractions(gateway);
        clearInvocations(gateway);
    }

    private static void closeVerifiedContext() {
        var gateway = context.getBean(S3PutGateway.class);
        try {
            verifyNoMoreInteractions(gateway);
        } finally {
            context.close();
        }
        verify(gateway).close();
        verifyNoMoreInteractions(gateway);
    }

    @AfterEach void auditBeforeFixtureReset(){
        try {
            if(activeAudit!=null){activeAudit.put("remainingDomainRows",jdbc().queryForMap("SELECT (SELECT count(*) FROM job) AS jobs,(SELECT count(*) FROM task) AS tasks,(SELECT count(*) FROM task_attempt) AS attempts,(SELECT count(*) FROM result_transfer) AS transfers"));}

        } finally { activeAudit=null; }
    }
    @ParameterizedTest @ValueSource(strings={"ISSUED_PUT","CREATING","READY","COMPLETING","VERIFIED","HELD_UNKNOWN"})
    void normalMultipartDeletionPreservesWholeV20Ownership(String stage)throws Exception{
        long project=project(),job=job(project,"COMPLETED");var transfer=normalMultipart(attempts(job),stage);var record=beginAudit("normal_"+stage,transfer);String before=(String)record.get("sourceBefore");
        service().delete(job);assertTrue(jdbc().queryForObject("SELECT source_snapshot=CAST(? AS jsonb) FROM held_result_transfer WHERE transfer_id=?",Boolean.class,before,transfer.getId()));
        assertNoTarget(transfer.getId());
        assertEquals(0L,jdbc().queryForObject("SELECT count(*) FROM result_transfer WHERE id=?",Long.class,transfer.getId()));String held=jdbc().queryForObject("SELECT to_jsonb(h)::text FROM held_result_transfer h WHERE transfer_id=?",String.class,transfer.getId());
        service().delete(job);assertEquals(held,jdbc().queryForObject("SELECT to_jsonb(h)::text FROM held_result_transfer h WHERE transfer_id=?",String.class,transfer.getId()));assertEquals(0L,jdbc().queryForObject("SELECT count(*) FROM job_deletion_file WHERE relative_path=?",Long.class,transfer.getObjectKey()));record.put("heldAfter",held);record.put("status","PASS");
    }
    @ParameterizedTest @ValueSource(strings={"job","project"})
    void confirmedMultipartOutputHandoffKeepsV21ProofAndExactVersion(String target)throws Exception{
        long project=project(),job=job(project,"COMPLETED"),attempt=attempts(job);jdbc().update("DELETE FROM render_output WHERE attempt_id=?",attempt);var transfer=normalMultipart(attempt,"VERIFIED");context.getBean(RenderOutputRepository.class).saveAndFlush(RenderOutput.verifiedMultipartS3(transfer,Instant.now()));var record=beginAudit("confirmed_mp_"+target,transfer);
        assertTrue(context.getBean(JobDeletionRepository.class).outputPaths(job).isEmpty());
        if(target.equals("job"))service().delete(job);else{assertTrue(context.getBean(ProjectDeletionService.class).request(project));context.getBean(ProjectDeletionService.class).progress(project);assertEquals(0L,jdbc().queryForObject("SELECT count(*) FROM project WHERE id=?",Long.class,project));}
        var retained=jdbc().queryForMap("SELECT source_snapshot->>'version_id' AS version,source_snapshot->'confirmed_output'->>'storage_version_id' AS output_version,source_snapshot->'confirmed_output'->>'verification_proof' AS output_proof,source_snapshot->'confirmed_output'->>'sha256' AS whole_sha,source_snapshot->'confirmed_output'->>'storage_checksum_value' AS composite FROM held_result_transfer WHERE transfer_id=?",transfer.getId());
        assertTarget(transfer.getId(), "e".repeat(64), "exact-mp-version", false);
        assertThrows(DataIntegrityViolationException.class, () -> jdbc().update("""
                UPDATE held_result_transfer SET source_snapshot=jsonb_set(jsonb_set(source_snapshot,
                    '{storage_checksum_type}',to_jsonb('FULL_OBJECT'::text)),
                    '{confirmed_output,storage_checksum_type}',to_jsonb('FULL_OBJECT'::text))
                WHERE transfer_id=?
                """, transfer.getId()));
        assertEquals("exact-mp-version",retained.get("version"));assertEquals("exact-mp-version",retained.get("output_version"));assertEquals("TRUSTED_WORKER_MULTIPART",retained.get("output_proof"));assertEquals("a".repeat(64),retained.get("whole_sha"));assertEquals(transfer.getStorageChecksumValue(),retained.get("composite"));assertEquals(0L,jdbc().queryForObject("SELECT count(*) FROM render_output WHERE result_transfer_id=?",Long.class,transfer.getId()));record.put("confirmedOwnership",retained);record.put("heldAfter",jdbc().queryForObject("SELECT source_snapshot::text FROM held_result_transfer WHERE transfer_id=?",String.class,transfer.getId()));record.put("status","PASS");
    }
    @Test void lateCreateReceiptAppendsOnlyWithinDetachedOwnership()throws Exception{
        long job=job(project(),"COMPLETED");var transfer=normalMultipart(attempts(job),"CREATING");var record=beginAudit("late_create_receipt",transfer);service().delete(job);String original=jdbc().queryForObject("SELECT source_snapshot::text FROM held_result_transfer WHERE transfer_id=?",String.class,transfer.getId());
        var repository=context.getBean(MultipartReceiptRepository.class);String receipt="{\"operation\":\"CREATE\",\"uploadId\":\"fixture-late-upload\",\"disposition\":\"UNKNOWN\"}";
        assertTrue(repository.retain(transfer.getId(),transfer.getBucket(),transfer.getObjectKey(),"CREATING",receipt));assertTrue(jdbc().queryForObject("SELECT source_snapshot-'late_multipart_receipt'=CAST(? AS jsonb) FROM held_result_transfer WHERE transfer_id=?",Boolean.class,original,transfer.getId()));String appended=jdbc().queryForObject("SELECT to_jsonb(h)::text FROM held_result_transfer h WHERE transfer_id=?",String.class,transfer.getId());
        assertTrue(repository.retain(transfer.getId(),transfer.getBucket(),transfer.getObjectKey(),"CREATING",receipt));assertFalse(repository.retain(transfer.getId(),"other",transfer.getObjectKey(),"CREATING",receipt));assertFalse(repository.retain(transfer.getId(),transfer.getBucket(),"other","CREATING",receipt));assertFalse(repository.retain(transfer.getId(),transfer.getBucket(),transfer.getObjectKey(),"READY",receipt));assertFalse(repository.retain(transfer.getId(),transfer.getBucket(),transfer.getObjectKey(),"CREATING",receipt.replace("fixture-late-upload","other-upload")));assertEquals(appended,jdbc().queryForObject("SELECT to_jsonb(h)::text FROM held_result_transfer h WHERE transfer_id=?",String.class,transfer.getId()));record.put("originalHeld",original);record.put("appendedHeld",appended);record.put("status","PASS");
    }
    @Test void directAttemptDeleteIsRestrictedUntilOwnershipHandoff()throws Exception{
        long job=job(project(),"COMPLETED"),last=attempts(job);long task=jdbc().queryForObject("SELECT task_id FROM task_attempt WHERE id=?",Long.class,last);long historical=jdbc().queryForObject("SELECT min(id) FROM task_attempt WHERE task_id=?",Long.class,task);var transfer=normalMultipart(historical,"COMPLETING");var record=beginAudit("fk_restrict",transfer);
        var failure=assertThrows(DataIntegrityViolationException.class,()->jdbc().update("DELETE FROM task_attempt WHERE id=?",historical));assertTrue(failure.getMostSpecificCause().getMessage().contains("fk_transfer_attempt"));assertEquals(1L,jdbc().queryForObject("SELECT count(*) FROM result_transfer WHERE id=?",Long.class,transfer.getId()));record.put("expectedConstraint","fk_transfer_attempt");service().delete(job);record.put("heldAfter",jdbc().queryForObject("SELECT source_snapshot::text FROM held_result_transfer WHERE transfer_id=?",String.class,transfer.getId()));record.put("status","PASS");
    }

    private void assertNoTarget(UUID transferId) {
        assertEquals(0L, jdbc().queryForObject(
                "SELECT count(*) FROM confirmed_output_cleanup WHERE transfer_id=?", Long.class, transferId));
    }

    private void assertTarget(UUID transferId, String fingerprint, String version, boolean blocked) {
        var target = jdbc().queryForMap("SELECT * FROM confirmed_output_cleanup WHERE transfer_id=?", transferId);
        assertEquals(fingerprint, target.get("storage_target_fingerprint"));
        assertEquals("fixture-bucket", target.get("bucket"));
        assertEquals(version, target.get("version_id"));
        assertEquals(blocked, target.get("reference_blocked"));
        assertEquals(false, target.get("can_delete"));
    }

    @Test void latePutObservationDoesNotCreateTarget() throws Exception {
        long projectId = project(), jobId = job(projectId, "COMPLETED"), attemptId = attempts(jobId);
        long taskId = jdbc().queryForObject("SELECT task_id FROM task_attempt WHERE id=?", Long.class, attemptId);
        Instant now = Instant.now();
        var transfer = new ResultTransfer(UUID.randomUUID(), taskId, attemptId, 1, "b".repeat(64),
                ResultTransfer.Purpose.NORMAL, "fixture-bucket", "late/" + UUID.randomUUID(), 68, "PNG", "a".repeat(64), now);
        transfer.recordPutAuthorization("c".repeat(64), now.plusSeconds(60), now);
        context.getBean(ResultTransferRepository.class).saveAndFlush(transfer);
        service().delete(jobId);
        context.getBean(PutReceiptRepository.class).retain(new PutReceiptRepository.Owner(jobId, projectId), transfer,
                HeadObjectResponse.builder().versionId("late").contentLength(68L)
                        .checksumSHA256(Base64.getEncoder().encodeToString(HexFormat.of().parseHex("a".repeat(64)))).build());
        assertEquals("late", jdbc().queryForObject("""
                SELECT source_snapshot->'late_put_receipt'->>'version_id' FROM held_result_transfer WHERE transfer_id=?
                """, String.class, transfer.getId()));
        assertNoTarget(transfer.getId());
    }

    @Test void liveReferenceBlocksAndVersionConflictPreservesBothOwners() throws Exception {
        long jobId = job(project(), "COMPLETED");
        UUID original = s3OutputFixture(jobId);
        String key = jdbc().queryForObject("SELECT object_key FROM result_transfer WHERE id=?", String.class, original);
        service().delete(jobId);
        String snapshot = heldSnapshot(original);
        long otherJob = job(project(), "COMPLETED");
        UUID other = s3OutputFixture(otherJob);
        jdbc().update("UPDATE render_output SET storage_object_key=? WHERE result_transfer_id=?", key, other);
        assertTarget(original, "c".repeat(64), "exact-s3-version", true);
        assertThrows(DataIntegrityViolationException.class, () -> service().delete(otherJob));
        jdbc().update("UPDATE result_transfer SET object_key=? WHERE id=?", key, other);
        assertThrows(DataIntegrityViolationException.class, () -> service().delete(otherJob));
        assertEquals(snapshot, heldSnapshot(original));
        assertNoTarget(other);
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM render_output WHERE result_transfer_id=?", Long.class, other));
        jdbc().update("UPDATE result_transfer SET version_id='v2' WHERE id=?", other);
        jdbc().update("UPDATE render_output SET storage_version_id='v2' WHERE result_transfer_id=?", other);
        assertTarget(original, "c".repeat(64), "exact-s3-version", true);
        service().delete(otherJob);
        assertTarget(original, "c".repeat(64), "exact-s3-version", false);
        assertTarget(other, "c".repeat(64), "v2", false);
        assertEquals(snapshot, heldSnapshot(original));
    }

    private String heldSnapshot(UUID transferId) {
        return jdbc().queryForObject("SELECT to_jsonb(h)::text FROM held_result_transfer h WHERE transfer_id=?",
                String.class, transferId);
    }

    @Test void projectRollbackAndFailureAfterCommitKeepExactTargets() throws Exception {
        long projectId = project();
        long firstJob = job(projectId, "COMPLETED"), lastJob = job(projectId, "COMPLETED");
        UUID first = s3OutputFixture(firstJob), last = s3OutputFixture(lastJob);
        var deletion = context.getBean(ProjectDeletionService.class);
        assertTrue(deletion.request(projectId));
        jdbc().update("UPDATE render_output SET storage_version_id='wrong' WHERE result_transfer_id=?", last);
        assertThrows(DataIntegrityViolationException.class, () -> deletion.progress(projectId));
        assertEquals(2L, jdbc().queryForObject("SELECT count(*) FROM result_transfer", Long.class));
        assertEquals(2L, jdbc().queryForObject("SELECT count(*) FROM render_output", Long.class));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class));
        assertNoTarget(first);
        assertNoTarget(last);

        jdbc().update("UPDATE render_output SET storage_version_id='exact-s3-version' WHERE result_transfer_id=?", last);
        // DB 커밋 후 첫 파일 처리에서 실패시켜 호출자가 성공 응답을 받지 못한 상태를 만든다.
        var storage = context.getBean(JobDeletionStorage.class);
        var failure = new IOException("커밋 후 응답 실패 검증");
        doThrow(failure).when(storage).delete(anyString(), anyString());
        assertSame(failure, assertThrows(UncheckedIOException.class, () -> deletion.progress(projectId)).getCause());
        String firstHeld = heldSnapshot(first), lastHeld = heldSnapshot(last);
        reset(storage);
        deletion.progress(projectId);
        assertEquals(firstHeld, heldSnapshot(first));
        assertEquals(lastHeld, heldSnapshot(last));
        assertTarget(first, "c".repeat(64), "exact-s3-version", false);
        assertTarget(last, "c".repeat(64), "exact-s3-version", false);
    }

    @Test void confirmedTargetSurvivesConcurrentDeletionAndRestartAfterCommit() throws Exception {
        long jobId = job(project(), "COMPLETED");
        UUID transferId = s3OutputFixture(jobId);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { start.await(); service().delete(jobId); return true; });
            var second = executor.submit(() -> { start.await(); service().delete(jobId); return true; });
            start.countDown();
            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertTrue(second.get(10, TimeUnit.SECONDS));
        }
        String before = heldSnapshot(transferId);
        closeVerifiedContext();
        context = open();
        service().delete(jobId);
        assertEquals(before, heldSnapshot(transferId));
        assertTarget(transferId, "c".repeat(64), "exact-s3-version", false);
    }

    @Test void unknownOwnerBlocksEvenAfterLiveTransferIsDetached() throws Exception {
        long jobId = job(project(), "COMPLETED");
        UUID original = s3OutputFixture(jobId);
        String key = jdbc().queryForObject("SELECT object_key FROM result_transfer WHERE id=?", String.class, original);
        service().delete(jobId);
        long otherJob = job(project(), "FAILED");
        var unknown = normalMultipart(attempts(otherJob), "HELD_UNKNOWN");
        jdbc().update("UPDATE result_transfer SET object_key=? WHERE id=?", key, unknown.getId());
        service().delete(otherJob);
        assertNoTarget(unknown.getId());
        assertTarget(original, "c".repeat(64), "exact-s3-version", true);
    }

    @Test void missingStorageFingerprintRollsBackConfirmedHandoff() throws Exception {
        long jobId = job(project(), "COMPLETED");
        UUID transferId = s3OutputFixture(jobId);
        jdbc().update("""
                UPDATE result_transfer SET storage_target_fingerprint=NULL, upload_authorized_until=NULL,
                    verification_proof='STORAGE_CHECKSUM', storage_checksum_type='FULL_OBJECT' WHERE id=?
                """, transferId);
        jdbc().update("""
                UPDATE render_output SET verification_proof='STORAGE_CHECKSUM', storage_checksum_type='FULL_OBJECT'
                WHERE result_transfer_id=?
                """, transferId);
        assertThrows(DataIntegrityViolationException.class, () -> service().delete(jobId));
        assertNoTarget(transferId);
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, transferId));
    }

    @ParameterizedTest
    @CsvSource({"job,true", "job,false", "request,true", "request,false", "progress,true", "progress,false"})
    void candidateAndDeletionSerializeOnProject(String path, boolean candidateFirst) throws Exception {
        long projectId = project(), jobId = job(projectId, "FAILED"), attemptId = attempts(jobId);
        long taskId = jdbc().queryForObject("SELECT task_id FROM task_attempt WHERE id=?", Long.class, attemptId);
        jdbc().update("DELETE FROM render_output WHERE task_id=?", taskId);
        jdbc().update("UPDATE task SET status='FAILED' WHERE id=?", taskId);
        String secret = RecoveryCredential.issue();
        String fingerprint = RecoveryCredential.fingerprint(context.getBean(JobRepository.class).findById(jobId).orElseThrow(),
                context.getBean(TaskRepository.class).findById(taskId).orElseThrow());
        jdbc().update("""
                UPDATE task_attempt SET status='FAILED', started_at=now(), execution_stopped_at=now(),
                    recovery_secret_hash=?, input_fingerprint=? WHERE id=?
                """, RecoveryCredential.hash(secret), fingerprint, attemptId);
        Instant now = Instant.now();
        var transfer = new ResultTransfer(UUID.randomUUID(), taskId, attemptId, 1, fingerprint,
                ResultTransfer.Purpose.CANDIDATE, "fixture-bucket", "candidate/" + UUID.randomUUID(), 68, "PNG", "a".repeat(64), now);
        transfer.recordPutAuthorization("c".repeat(64), now.plusSeconds(60), now);
        transfer.recordAuthorizedPutVerification("candidate-v1", Base64.getEncoder().encodeToString(HexFormat.of().parseHex("a".repeat(64))), now);
        context.getBean(ResultTransferRepository.class).saveAndFlush(transfer);
        var finalizer = context.getBean(ResultTransferFinalizeService.class);
        var transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        var deletion = context.getBean(ProjectDeletionService.class);
        boolean progress = path.equals("progress");
        if (progress) assertTrue(deletion.request(projectId));
        boolean accepted = candidateFirst && !progress;
        Runnable candidate = () -> {
            if (accepted) {
                assertEquals("ACCEPTED", finalizer.finalizeCandidate(attemptId, transfer.getId(), secret).status());
            } else {
                var failure = assertThrows(BusinessException.class,
                        () -> finalizer.finalizeCandidate(attemptId, transfer.getId(), secret));
                assertEquals(path.equals("job") ? TaskErrorCode.TASK_OWNERSHIP_INVALID : ProjectErrorCode.PROJECT_DELETING,
                        failure.getErrorCode());
            }
        };
        Runnable delete = () -> {
            try {
                switch (path) {
                    case "job" -> service().delete(jobId);
                    case "request" -> assertTrue(deletion.request(projectId));
                    case "progress" -> deletion.progress(projectId);
                    default -> throw new AssertionError(path);
                }
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var waiters = transactions.execute(status -> {
                // 제삼의 연결이 Project를 잡고 두 실제 서비스가 순서대로 잠금 대기에 들어가게 한다.
                context.getBean(ProjectRepository.class).findByIdForUpdate(projectId).orElseThrow();
                var first = executor.submit(candidateFirst ? candidate : delete);
                awaitProjectWaiters(1);
                var second = executor.submit(candidateFirst ? delete : candidate);
                awaitProjectWaiters(2);
                return List.of(first, second);
            });
            for (var waiter : waiters) waiter.get(10, TimeUnit.SECONDS);
        }
        verify(context.getBean(S3PutGateway.class), times(accepted ? 1 : 0)).targetFingerprint();
        if (path.equals("job")) service().delete(jobId);
        else {
            deletion.progress(projectId);
            deletion.progress(projectId);
        }
        assertEquals(TaskErrorCode.TASK_OWNERSHIP_INVALID, assertThrows(BusinessException.class,
                () -> finalizer.finalizeCandidate(attemptId, transfer.getId(), secret)).getErrorCode());
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM render_output", Long.class));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM result_transfer", Long.class));
        if (accepted) {
            assertTarget(transfer.getId(), "c".repeat(64), "candidate-v1", false);
        } else {
            assertNoTarget(transfer.getId());
            assertFalse(heldSnapshot(transfer.getId()).contains("confirmed_output"));
        }
    }

    private void awaitProjectWaiters(int expected) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (jdbc().queryForObject("""
                WITH RECURSIVE blocked(pid) AS (
                    SELECT pg_backend_pid()
                    UNION
                    SELECT a.pid FROM pg_locks a JOIN blocked b ON b.pid = ANY(pg_blocking_pids(a.pid)) WHERE NOT a.granted
                )
                SELECT count(*) - 1 FROM blocked
                """, Integer.class) < expected) {
            assertTrue(System.nanoTime() < deadline, "Project 잠금 대기 연결 부족");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "empty", "plan", "manifest", "number", "size", "sha", "etag", "project"})
    void corruptMultipartRollsBackHandoff(String damage) throws Exception {
        long projectId = project();
        boolean batch = damage.equals("project");
        UUID first = batch ? s3OutputFixture(job(projectId, "COMPLETED")) : null;
        long jobId = job(projectId, "COMPLETED"), attemptId = attempts(jobId);
        jdbc().update("DELETE FROM render_output WHERE attempt_id=?", attemptId);
        var transfer = normalMultipart(attemptId, "VERIFIED");
        context.getBean(RenderOutputRepository.class).saveAndFlush(RenderOutput.verifiedMultipartS3(transfer, Instant.now()));
        String mutation = switch (damage) {
            case "missing", "project" -> "multipart_receipt=(multipart_receipt::jsonb - 'listParts')::text";
            case "empty" -> "multipart_receipt=jsonb_set(multipart_receipt::jsonb,'{listParts}','[]')::text";
            case "plan" -> "multipart_plan=jsonb_set(multipart_plan::jsonb,'{metadata,executionRound}','2')::text";
            case "manifest" -> "multipart_completion_manifest=jsonb_set(multipart_completion_manifest::jsonb,'{parts,0,sha256}',to_jsonb(repeat('a',64)))::text";
            case "number" -> "multipart_receipt=jsonb_set(multipart_receipt::jsonb,'{listParts,0,partNumber}','2')::text";
            case "size" -> "multipart_receipt=jsonb_set(multipart_receipt::jsonb,'{listParts,0,size}','1')::text";
            case "sha" -> "multipart_receipt=jsonb_set(multipart_receipt::jsonb,'{listParts,0,checksumSHA256}',to_jsonb('bad'::text))::text";
            case "etag" -> "multipart_receipt=jsonb_set(multipart_receipt::jsonb,'{listParts,0,etag}',to_jsonb('bad'::text))::text";
            default -> throw new AssertionError(damage);
        };
        jdbc().update("UPDATE result_transfer SET " + mutation + " WHERE id=?", transfer.getId());
        if (batch) {
            var deletion = context.getBean(ProjectDeletionService.class);
            assertTrue(deletion.request(projectId));
            assertThrows(DataIntegrityViolationException.class, () -> deletion.progress(projectId));
            assertNoTarget(first);
        } else {
            assertThrows(DataIntegrityViolationException.class, () -> service().delete(jobId));
        }
        assertEquals(batch ? 2L : 1L, jdbc().queryForObject("SELECT count(*) FROM result_transfer", Long.class));
        assertEquals(batch ? 2L : 1L, jdbc().queryForObject("SELECT count(*) FROM render_output", Long.class));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transfer.getId()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"bucket", "object_key", "version_id", "multipart_upload_id"})
    void rejectsMatchingBlankIdentifiersAndPreservesOriginalText(String field) throws Exception {
        long jobId = job(project(), "COMPLETED");
        UUID id;
        if (field.equals("multipart_upload_id")) {
            long attemptId = attempts(jobId);
            jdbc().update("DELETE FROM render_output WHERE attempt_id=?", attemptId);
            var transfer = normalMultipart(attemptId, "VERIFIED");
            context.getBean(RenderOutputRepository.class).saveAndFlush(RenderOutput.verifiedMultipartS3(transfer, Instant.now()));
            id = transfer.getId();
        } else {
            id = s3OutputFixture(jobId);
        }

        for (String blank : List.of("\t", "\n", " \r\n\t", "\u001c\u1680\u2003\u2028\u205f\u3000")) {
            assertTrue(blank.isBlank());
            assertThrows(IllegalArgumentException.class, () -> ResultLocator.s3("bucket", blank, "v1"));
            setMatchingIdentifiers(id, field, blank);
            var failure = assertThrows(DataIntegrityViolationException.class, () -> service().delete(jobId));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("ck_confirmed_cleanup_target"));
            assertNoTarget(id);
        }

        String original = "\t 원문 " + id + " \n";
        setMatchingIdentifiers(id, field, original);
        service().delete(jobId);
        assertEquals(original, jdbc().queryForObject("""
                SELECT source_snapshot->>CAST(? AS text) FROM held_result_transfer
                WHERE transfer_id=? AND confirmed_cleanup_target
                """, String.class, field, id));
        assertFalse(jdbc().queryForObject("SELECT can_delete FROM confirmed_output_cleanup WHERE transfer_id=?", Boolean.class, id));
    }

    private void setMatchingIdentifiers(UUID id, String field, String value) {
        if (field.equals("multipart_upload_id")) {
            assertEquals(1, jdbc().update("""
                    UPDATE result_transfer SET multipart_upload_id=?,
                        multipart_receipt=jsonb_set(multipart_receipt::jsonb,'{uploadId}',to_jsonb(?::text))::text
                    WHERE id=?
                    """, value, value, id));
        } else {
            assertEquals(1, jdbc().update("UPDATE result_transfer SET " + field + "=? WHERE id=?", value, id));
            assertEquals(1, jdbc().update("UPDATE render_output SET storage_" + field + "=? WHERE result_transfer_id=?", value, id));
        }
    }

    @Test void malformedSnapshotCannotPassCleanupCheck() throws Exception {
        long jobId = job(project(), "COMPLETED");
        UUID id = s3OutputFixture(jobId);
        service().delete(jobId);
        String before = heldSnapshot(id);
        for (String mutation : List.of(
                "null", "[]", "0", "false", "\"1\"", "-1")) {
            for (String field : List.of("task_id", "attempt_id", "expected_size", "confirmed_output,id",
                    "confirmed_output,task_id", "confirmed_output,attempt_id", "confirmed_output,file_size")) {
                rejectSnapshot(id, field, mutation);
            }
        }
        for (String field : List.of("confirmed_output", "version_id", "bucket", "object_key", "storage_target_fingerprint",
                "upload_authorized_until", "worker_whole_sha256", "storage_checksum_value", "verification_proof",
                "confirmed_output,sha256", "confirmed_output,storage_version_id", "confirmed_output,result_transfer_id")) {
            rejectSnapshot(id, field, "null");
            rejectSnapshot(id, field, "123");
        }
        rejectSnapshot(id, "upload_authorized_until", "\"2026-02-31T12:00:00Z\"");
        rejectSnapshot(id, "storage_target_fingerprint", "\"bad\"");
        rejectSnapshot(id, "worker_whole_sha256", "\"bad\"");
        for (String type : List.of("FULL_OBJECT", "COMPOSITE")) {
            assertThrows(DataIntegrityViolationException.class, () -> jdbc().update("""
                    UPDATE held_result_transfer SET source_snapshot=jsonb_set(jsonb_set(source_snapshot,
                        '{storage_checksum_type}',to_jsonb(?::text)),'{confirmed_output,storage_checksum_type}',to_jsonb(?::text))
                    WHERE transfer_id=?
                    """, type, type, id));
        }
        // 양쪽이 같은 값이어도 proof에 맞지 않는 타입이면 거부한다.
        assertThrows(DataIntegrityViolationException.class, () -> jdbc().update("""
                UPDATE held_result_transfer SET source_snapshot=jsonb_set(jsonb_set(source_snapshot,
                    '{verification_proof}',to_jsonb('STORAGE_CHECKSUM'::text)),
                    '{confirmed_output,verification_proof}',to_jsonb('STORAGE_CHECKSUM'::text))
                WHERE transfer_id=?
                """, id));
        assertTrue(jdbc().queryForObject("""
                SELECT source_snapshot->'storage_checksum_type' = 'null'::jsonb
                    AND source_snapshot->'confirmed_output'->'storage_checksum_type' = 'null'::jsonb
                FROM held_result_transfer WHERE transfer_id=?
                """, Boolean.class, id));
        assertEquals(before, heldSnapshot(id));
        assertTarget(id, "c".repeat(64), "exact-s3-version", false);
    }

    private void rejectSnapshot(UUID id, String field, String value) {
        assertThrows(DataIntegrityViolationException.class, () -> jdbc().update("""
                UPDATE held_result_transfer SET source_snapshot=jsonb_set(source_snapshot,?::text[],?::jsonb)
                WHERE transfer_id=?
                """, "{" + field + "}", value, id), field + " " + value);
    }

    @Test void upgradeLongLocatorsAndDeleteThroughService() throws Exception {
        verifyStorageCalls();
        var previous = context;
        String schema = SCHEMA + "_long";
        try {
            context = open(schema, "21");
            assertEquals("21", jdbc().queryForObject("SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1", String.class));
            long projectId = project();
            var keys = new LinkedHashMap<UUID, String>();
            var versions = new LinkedHashMap<UUID, String>();
            for (boolean unicode : List.of(false, true)) {
                UUID id = s3OutputFixture(job(projectId, "COMPLETED"));
                String key = randomLocator(unicode, 700);
                String version = randomLocator(unicode, 4096);
                jdbc().update("UPDATE result_transfer SET object_key=?, version_id=? WHERE id=?", key, version, id);
                jdbc().update("UPDATE render_output SET storage_object_key=?, storage_version_id=? WHERE result_transfer_id=?", key, version, id);
                keys.put(id, key);
                versions.put(id, version);
            }
            // 원문 복합 인덱스가 실제로 한계를 넘는지 기존 행마다 확인한다.
            for (UUID id : keys.keySet()) {
                var failure = assertThrows(DataAccessException.class, () -> jdbc().execute(
                        "CREATE UNIQUE INDEX oversized_locator ON render_output(storage_bucket,storage_object_key,storage_version_id)"
                                + " WHERE result_transfer_id='" + id + "'"));
                assertEquals("54000", assertInstanceOf(SQLException.class, failure.getMostSpecificCause()).getSQLState());
            }
            closeVerifiedContext();
            context = open(schema, "latest");
            var deletion = context.getBean(ProjectDeletionService.class);
            assertTrue(deletion.request(projectId));
            deletion.progress(projectId);
            keys.forEach((id, key) -> {
                assertTarget(id, "c".repeat(64), versions.get(id), false);
                assertEquals(key, jdbc().queryForObject("SELECT object_key FROM confirmed_output_cleanup WHERE transfer_id=?", String.class, id));
            });
        } finally {
            try {
                if (context != previous && context.isActive()) closeVerifiedContext();
            } finally {
                context = previous;
                jdbc().execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    private String randomLocator(boolean unicode, int length) {
        var random = new Random(length);
        var value = new StringBuilder();
        while (value.length() < length) {
            value.append((char) (unicode ? 0xac00 + random.nextInt(11172) : 33 + random.nextInt(94)));
        }
        return value.toString();
    }

    @Test void measureProtectionViewWithHistoricalVersions() throws Exception {
        long jobId = job(project(), "COMPLETED");
        UUID seed = s3OutputFixture(jobId);
        service().delete(jobId);
        var plans = new LinkedHashMap<String, Object>();
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
            status.setRollbackOnly();
            jdbc().update("DELETE FROM held_result_transfer WHERE transfer_id<>?", seed);
            jdbc().execute("""
                    INSERT INTO held_result_transfer(transfer_id,job_id,project_id,source_snapshot,state,reason,held_at)
                    SELECT id,1,1,jsonb_build_object('id',id,'object_key','ordinary/' || n,'bucket','fixture-bucket'),
                        'HELD','DOMAIN_DELETION',now()
                    FROM (SELECT gen_random_uuid() id, n FROM generate_series(1,30000) n) rows
                    """);
            jdbc().update("""
                    INSERT INTO held_result_transfer(transfer_id,job_id,project_id,source_snapshot,state,reason,held_at,confirmed_cleanup_target)
                    SELECT id,1,1,source_snapshot || jsonb_build_object('id',id,'version_id',v,'confirmed_output',
                        (source_snapshot->'confirmed_output') || jsonb_build_object('result_transfer_id',id,'storage_version_id',v,'id',n)),
                        'HELD','DOMAIN_DELETION',now(),true
                    FROM held_result_transfer CROSS JOIN
                        (SELECT gen_random_uuid() id, 'history-' || n v, n FROM generate_series(1,500) n) rows
                    WHERE transfer_id=?
                    """, seed);
            jdbc().execute("ANALYZE held_result_transfer");
            String query = "EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM confirmed_output_cleanup";
            plans.put("single", jdbc().queryForList(query + " WHERE transfer_id=?", String.class, seed));
            plans.put("all", jdbc().queryForList(query, String.class));
            assertTrue(jdbc().queryForObject("SELECT count(*) = 501 AND NOT bool_or(can_delete) FROM confirmed_output_cleanup", Boolean.class));
        });
        String root = System.getenv("TEST_RUN_ROOT");
        if (root != null) Files.writeString(Path.of(root, "cleanup-plans.json"), AUDIT_JSON.writeValueAsString(plans), StandardOpenOption.CREATE_NEW);
    }

    private UUID s3OutputFixture(long jobId) throws Exception {
        long attemptId = attempts(jobId);
        jdbc().update("DELETE FROM render_output WHERE attempt_id=?", attemptId);
        long taskId = jdbc().queryForObject("SELECT task_id FROM task_attempt WHERE id=?", Long.class, attemptId);
        Instant now = Instant.now();
        var transfer = new ResultTransfer(UUID.randomUUID(), taskId, attemptId, 1, "b".repeat(64),
                ResultTransfer.Purpose.NORMAL, "fixture-bucket", "objects/" + UUID.randomUUID(), 68, "PNG", "a".repeat(64), now);
        transfer.recordPutAuthorization("c".repeat(64), now.plusSeconds(60), now);
        transfer.recordAuthorizedPutVerification("exact-s3-version", Base64.getEncoder().encodeToString(HexFormat.of().parseHex("a".repeat(64))), now);
        context.getBean(ResultTransferRepository.class).saveAndFlush(transfer);
        context.getBean(RenderOutputRepository.class).saveAndFlush(RenderOutput.verifiedS3(transfer, now));
        return transfer.getId();
    }

    @ParameterizedTest @ValueSource(strings = {"job", "project"})
    void s3OwnershipFixtureDeletionRetainsExactOutputAndNeverQueuesObjectKey(String target) throws Exception {
        long projectId = project(), jobId = job(projectId, "COMPLETED"); UUID transferId = s3OutputFixture(jobId);
        assertTrue(context.getBean(JobDeletionRepository.class).outputPaths(jobId).isEmpty());
        assertEquals(ResultStorageBackend.S3, context.getBean(OutputQueryService.class).get(jobId, 1).storageBackend());
        if ("project".equals(target)) {
            var deletion = context.getBean(ProjectDeletionService.class); assertTrue(deletion.request(projectId)); deletion.progress(projectId);
        } else service().delete(jobId);
        assertTarget(transferId, "c".repeat(64), "exact-s3-version", false);
        var snapshot = jdbc().queryForMap("""
                SELECT source_snapshot->>'bucket' AS bucket, source_snapshot->>'version_id' AS version,
                    source_snapshot->'confirmed_output'->>'storage_version_id' AS output_version,
                    source_snapshot->'confirmed_output'->>'result_transfer_id' AS output_transfer,
                    source_snapshot->'confirmed_output'->>'verification_proof' AS proof,
                    source_snapshot->>'attempt_id' AS source_attempt
                FROM held_result_transfer WHERE transfer_id=?
                """, transferId);
        assertEquals("fixture-bucket", snapshot.get("bucket")); assertEquals("exact-s3-version", snapshot.get("version"));
        assertEquals("exact-s3-version", snapshot.get("output_version")); assertEquals(transferId.toString(), snapshot.get("output_transfer"));
        assertEquals("AUTHORIZED_SINGLE_PUT", snapshot.get("proof")); assertNotNull(snapshot.get("source_attempt"));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, transferId));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM render_output WHERE result_transfer_id=?", Long.class, transferId));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file WHERE relative_path LIKE 'objects/%'", Long.class));
    }

    @Test void failedS3OwnershipFixtureDeletionRollsBackDeferredReferenceAndHandoff() throws Exception {
        long jobId = job(project(), "COMPLETED"); UUID transferId = s3OutputFixture(jobId);
        jdbc().execute("CREATE FUNCTION reject_s3_owner_delete() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '검증용 삭제 실패'; END $$");
        jdbc().execute("CREATE TRIGGER reject_s3_owner_delete BEFORE DELETE ON task_attempt FOR EACH ROW EXECUTE FUNCTION reject_s3_owner_delete()");
        try {
            assertThrows(RuntimeException.class, () -> service().delete(jobId));
            assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, transferId));
            assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM render_output WHERE result_transfer_id=?", Long.class, transferId));
            assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transferId));
        } finally { jdbc().execute("DROP TRIGGER reject_s3_owner_delete ON task_attempt"); jdbc().execute("DROP FUNCTION reject_s3_owner_delete()"); }
        service().delete(jobId);
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transferId));
    }
    private static final String SCHEMA = "rg_delete_" + UUID.randomUUID().toString().replace("-", "");
    private static ConfigurableApplicationContext context;
    private static Path directory;

    @Configuration(proxyBeanMethods = false)
    @Profile("job-deletion-test")
    static class StorageConfiguration {
        @Bean @Primary
        S3PutProperties fixtureProperties() {
            var properties = mock(S3PutProperties.class);
            when(properties.testEnabled()).thenReturn(true);
            when(properties.bucket()).thenReturn("fixture-bucket");
            return properties;
        }
        @Bean
        S3PutGateway fixtureGateway() {
            var gateway = mock(S3PutGateway.class);
            when(gateway.targetFingerprint()).thenReturn("c".repeat(64));
            return gateway;
        }
        @Bean @Primary
        JobDeletionStorage deletionStorage(RenderGridProperties renderGridProperties, OutputStorage outputStorage) {
            return spy(new JobDeletionStorage(renderGridProperties, outputStorage));
        }
        @Bean @Primary
        OutputPreviewService previewService() { return mock(OutputPreviewService.class); }
    }

    private static ConfigurableApplicationContext open() {
        return open(SCHEMA, "latest");
    }

    private static ConfigurableApplicationContext open(String schema, String target) {
        return new SpringApplicationBuilder(ServerApplication.class, StorageConfiguration.class)
                .profiles("job-deletion-test").web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("delete-test", Map.ofEntries(
                        Map.entry("rendergrid.worker.api-token", "test-token"),
                        Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")),
                        Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                        Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                        Map.entry("spring.datasource.hikari.schema", schema),
                        Map.entry("spring.flyway.default-schema", schema),
                        Map.entry("spring.flyway.target", target),
                        Map.entry("spring.jpa.properties.hibernate.default_schema", schema),
                        Map.entry("rendergrid.projects-directory", directory.resolve("projects").toString()),
                        Map.entry("rendergrid.outputs-directory", directory.resolve("outputs").toString()),
                        Map.entry("rendergrid.analysis-directory", directory.resolve("analysis").toString())
                )))).run();
    }

    @BeforeAll static void start() throws Exception { String run=System.getenv("TEST_RUN_ROOT");directory=run==null?Files.createTempDirectory("rendergrid-delete-"):Files.createTempDirectory(Path.of(run),"job-deletion-");context=open(); }
    @BeforeEach void clear() {
        reset(context.getBean(JobDeletionStorage.class));
        reset(context.getBean(OutputPreviewService.class));
        jdbc().execute("TRUNCATE render_output, task_attempt, task, job, project, worker, job_deletion_file CASCADE");
    }
    @AfterAll static void stop() {
        if (context != null) {
            try {
                String runRoot = System.getenv("TEST_RUN_ROOT");
                if (runRoot != null) {
                    OWNERSHIP_AUDIT.put("fkMetadata",jdbc().queryForList("SELECT conname,confdeltype,condeferrable,condeferred FROM pg_constraint WHERE connamespace=(SELECT oid FROM pg_namespace WHERE nspname=?) AND conname IN ('fk_transfer_attempt','fk_output_transfer_owner') ORDER BY conname",SCHEMA));
                    // 단독 삭제 검증의 기존 파일명은 유지하고 PUT과 함께 실행할 때는 분리한다.
                    boolean shared = System.getenv("TEST_PUT_EVIDENCE") != null
                            || "true".equals(System.getenv("TEST_READER_EXR"));
                    Path target = Path.of(runRoot, shared ? "deletion-observed.json" : "observed.json");
                    Files.writeString(target, AUDIT_JSON.writeValueAsString(OWNERSHIP_AUDIT), StandardOpenOption.CREATE_NEW);
                }
            }catch(IOException failure){throw new UncheckedIOException(failure);}
            finally {try{jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE");}finally{closeVerifiedContext();}}
        }
    }
    private static JdbcTemplate jdbc() { return context.getBean(JdbcTemplate.class); }
    private JobDeletionService service() { return context.getBean(JobDeletionService.class); }
    private long project() throws IOException {
        String folder = UUID.randomUUID().toString();
        write("projects/" + folder + "/archive.zip");
        write("projects/" + folder + "/files/scene.blend");
        return jdbc().queryForObject("INSERT INTO project(name, archive_path, created_at) VALUES ('fixture', ?, now()) RETURNING id",
                Long.class, folder + "/archive.zip");
    }
    private long job(long projectId, String status) {
        return jdbc().queryForObject("""
                INSERT INTO job(project_id, blend_file_path, scene_name, start_frame, end_frame, status, created_at)
                VALUES (?, 'scene.blend', 'Scene', 1, 1, ?, now()) RETURNING id
                """, Long.class, projectId, status);
    }
    private Path archive(long projectId) {
        return directory.resolve("projects").resolve(jdbc().queryForObject("SELECT archive_path FROM project WHERE id = ?", String.class, projectId));
    }
    private Path write(String path) throws IOException {
        Path target = directory.resolve(path);
        Files.createDirectories(target.getParent());
        return Files.writeString(target, "fixture");
    }
    private long attempts(long jobId) throws IOException {
        long taskId = jdbc().queryForObject("""
                INSERT INTO task(job_id, frame_number, status, execution_round, retry_count, created_at, updated_at)
                VALUES (?, 1, 'COMPLETED', 1, 1, now(), now()) RETURNING id
                """, Long.class, jobId);
        long workerId = jdbc().queryForObject("INSERT INTO worker(name, status, created_at) VALUES ('fixture', 'IDLE', now()) RETURNING id", Long.class);
        long lastAttemptId = 0;
        for (int number = 1; number <= 2; number++) {
            lastAttemptId = jdbc().queryForObject("""
                    INSERT INTO task_attempt(task_id, worker_id, execution_round, attempt_number, status, lease_expires_at, assigned_at)
                    VALUES (?, ?, 1, ?, ?, now(), now()) RETURNING id
                    """, Long.class, taskId, workerId, number, number == 1 ? "FAILED" : "COMPLETED");
            write("outputs/attempt-results/" + lastAttemptId + "/result");
            write("outputs/attempt-results/" + lastAttemptId + "/leftover.tmp");
            write("outputs/attempt-logs/" + lastAttemptId + ".log");
            write("outputs/attempt-logs/" + lastAttemptId + "-interrupted.tmp");
        }
        jdbc().update("UPDATE task SET current_attempt_id = ? WHERE id = ?", lastAttemptId, taskId);
        jdbc().update("""
                INSERT INTO render_output(task_id, attempt_id, storage_path, file_format, file_size, created_at)
                VALUES (?, ?, ?, 'PNG', 7, now())
                """, taskId, lastAttemptId, "attempt-results/" + lastAttemptId + "/result");
        return lastAttemptId;
    }

    private ConfirmedOutput exrOutput(long jobId) throws IOException {
        attempts(jobId);
        jdbc().update("UPDATE render_output SET file_format = 'EXR'");
        return context.getBean(OutputQueryService.class).get(jobId, 1);
    }

    private OutputPreviewService.Preview preview() throws IOException {
        Path workspace = Files.createTempDirectory(directory, "preview-");
        ImageIO.write(new BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB), "png", workspace.resolve("preview.png").toFile());
        return new OutputPreviewService.Preview(workspace);
    }

    @Test void previewSurvivesRestartWithoutChangingStateAndIsDeletedWithAttempt() throws Exception {
        long jobId = job(project(), "COMPLETED");
        ConfirmedOutput output = exrOutput(jobId);
        Path original = directory.resolve("outputs").resolve(output.storagePath());
        byte[] bytes = Files.readAllBytes(original);
        when(context.getBean(OutputPreviewService.class).create(any())).thenAnswer(invocation -> preview());
        byte[] first;
        try (var input = context.getBean(OutputPreviewCacheService.class).open(jobId, output)) { first = input.readAllBytes(); }
        assertArrayEquals(bytes, Files.readAllBytes(original));
        assertEquals("COMPLETED", jdbc().queryForObject("SELECT status FROM job WHERE id = ?", String.class, jobId));
        assertEquals("COMPLETED", jdbc().queryForObject("SELECT status FROM task WHERE job_id = ?", String.class, jobId));
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM render_output", Long.class));
        verify(context.getBean(OutputPreviewService.class), times(1)).create(any());
        closeVerifiedContext();
        context = open();
        try (var input = context.getBean(OutputPreviewCacheService.class).open(jobId, output)) { assertArrayEquals(first, input.readAllBytes()); }
        verifyNoInteractions(context.getBean(OutputPreviewService.class));
        service().delete(jobId);
        assertFalse(Files.exists(original.getParent()));
        assertEquals("JOB_NOT_FOUND", assertThrows(BusinessException.class,
                () -> context.getBean(OutputPreviewCacheService.class).open(jobId, output)).getErrorCode().getCode());
    }

    @Test void deletionDuringConversionDoesNotWaitForBlenderOrRecreateCache() throws Exception {
        long jobId = job(project(), "COMPLETED");
        ConfirmedOutput output = exrOutput(jobId);
        Path attemptDirectory = directory.resolve("outputs").resolve(output.storagePath()).getParent();
        CountDownLatch converting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(context.getBean(OutputPreviewService.class).create(any())).thenAnswer(invocation -> {
            converting.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return preview();
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var generation = executor.submit(() -> {
                try (var input = context.getBean(OutputPreviewCacheService.class).open(jobId, output)) { return input.readAllBytes(); }
            });
            try {
                assertTrue(converting.await(5, TimeUnit.SECONDS));
                executor.submit(() -> { service().delete(jobId); return true; }).get(5, TimeUnit.SECONDS);
                assertFalse(Files.exists(attemptDirectory));
            } finally { release.countDown(); }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> generation.get(5, TimeUnit.SECONDS));
            assertInstanceOf(BusinessException.class, failure.getCause());
            assertEquals("JOB_NOT_FOUND", ((BusinessException) failure.getCause()).getErrorCode().getCode());
        }
        assertFalse(Files.exists(attemptDirectory));
        try (var files = Files.list(directory)) {
            assertTrue(files.noneMatch(file -> file.getFileName().toString().startsWith("preview-")));
        }
    }

    @Test void openedCacheStreamAndDeletionDoNotExposeDeletedJobAgain() throws Exception {
        long jobId = job(project(), "COMPLETED");
        ConfirmedOutput output = exrOutput(jobId);
        when(context.getBean(OutputPreviewService.class).create(any())).thenAnswer(invocation -> preview());
        var cacheService = context.getBean(OutputPreviewCacheService.class);
        try (var input = cacheService.open(jobId, output)) {
            // OS가 열린 파일 삭제를 거부하면 기존 삭제 목록을 남겨 스트림 종료 후 재시도한다.
            try { service().delete(jobId); }
            catch (IOException failure) { assertNotNull(failure.getMessage()); }
            assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job WHERE id = ?", Long.class, jobId));
            assertEquals("JOB_NOT_FOUND", assertThrows(BusinessException.class, () -> cacheService.open(jobId, output)).getErrorCode().getCode());
            assertTrue(input.readAllBytes().length > 0);
        }
        service().delete(jobId);
        assertFalse(Files.exists(directory.resolve("outputs").resolve(output.storagePath()).getParent()));
    }

    @ParameterizedTest @ValueSource(strings = {"COMPLETED", "PARTIALLY_COMPLETED", "FAILED", "CANCELLED"})
    void deletesGraphAllAttemptsButKeepsProjectAndAllowsRepeatedDeletion(String status) throws Exception {
        long projectId = project();
        Path projectDirectory = archive(projectId).getParent();
        long jobId = job(projectId, status);
        long attemptId = attempts(jobId);
        List<Long> attemptIds = jdbc().queryForList("SELECT id FROM task_attempt ORDER BY id", Long.class);
        Path unrelated = write("outputs/attempt-results/staging/unrelated.tmp");
        service().delete(jobId);
        service().delete(jobId);
        service().delete(Long.MAX_VALUE);
        for (String table : List.of("render_output", "task_attempt", "task", "job", "job_deletion_file")) {
            assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM " + table, Long.class), table);
        }
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM worker", Long.class));
        assertTrue(Files.exists(projectDirectory));
        assertFalse(Files.exists(directory.resolve("outputs/attempt-results/" + attemptId)));
        for (long id : attemptIds) {
            assertFalse(Files.exists(directory.resolve("outputs/attempt-logs/" + id + ".log")));
            assertFalse(Files.exists(directory.resolve("outputs/attempt-logs/" + id + "-interrupted.tmp")));
            assertFalse(Files.exists(directory.resolve("outputs/attempt-results/" + id)));
        }
        assertTrue(Files.exists(unrelated));
    }

    @ParameterizedTest @ValueSource(strings = {"PENDING", "RUNNING", "CANCELLING"})
    void rejectsActiveJobsWithoutChangingDataOrFiles(String status) throws Exception {
        long projectId = project();
        long jobId = job(projectId, status);
        Path archive = archive(projectId);
        assertEquals("JOB_DELETE_NOT_ALLOWED", assertThrows(BusinessException.class, () -> service().delete(jobId)).getErrorCode().getCode());
        assertTrue(Files.exists(archive));
        assertEquals(status, jdbc().queryForObject("SELECT status FROM job WHERE id = ?", String.class, jobId));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class));
    }

    @ParameterizedTest @ValueSource(strings = {"FAILED", "CANCELLED"})
    void deletesAllUnconfirmedAttemptFilesWithoutRenderOutput(String status) throws Exception {
        long jobId = job(project(), status);
        attempts(jobId);
        List<Long> attemptIds = jdbc().queryForList("SELECT id FROM task_attempt ORDER BY id", Long.class);
        jdbc().update("DELETE FROM render_output");
        jdbc().update("UPDATE task SET status = ?", status);
        jdbc().update("UPDATE task_attempt SET status = ?", status);
        for (long attemptId : attemptIds) {
            write("outputs/attempt-results/" + attemptId + "/previews/v1/999.png");
        }
        service().delete(jobId);
        for (long attemptId : attemptIds) {
            assertFalse(Files.exists(directory.resolve("outputs/attempt-results/" + attemptId)));
            assertFalse(Files.exists(directory.resolve("outputs/attempt-logs/" + attemptId + ".log")));
            assertFalse(Files.exists(directory.resolve("outputs/attempt-logs/" + attemptId + "-interrupted.tmp")));
        }
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class));
    }

    @Test void preservesSharedAndUnusedProjects() throws Exception {
        long shared = project();
        long unused = project();
        long deleted = job(shared, "CANCELLED");
        long retained = job(shared, "RUNNING");
        long completed = job(shared, "COMPLETED");
        attempts(completed);
        long failed = job(shared, "FAILED");
        jdbc().update("""
                INSERT INTO task(job_id, frame_number, status, execution_round, retry_count, created_at, updated_at)
                VALUES (?, 1, 'FAILED', 1, 3, now(), now())
                """, failed);
        Path sharedArchive = archive(shared);
        Path unusedArchive = archive(unused);
        service().delete(deleted);
        assertTrue(Files.exists(sharedArchive));
        assertTrue(Files.exists(unusedArchive));
        assertEquals("RUNNING", jdbc().queryForObject("SELECT status FROM job WHERE id = ?", String.class, retained));
        assertEquals(2L, jdbc().queryForObject("SELECT count(*) FROM project", Long.class));
        context.getBean(TaskFailureService.class).retry(failed);
        assertEquals("RUNNING", jdbc().queryForObject("SELECT status FROM job WHERE id = ?", String.class, failed));
        try (var input = context.getBean(OutputQueryController.class).download(completed, 1).getBody().getInputStream()) {
            assertEquals("fixture", new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test void creationWinningProjectLockPreservesProjectForNewJob() throws Exception {
        long projectId = project();
        long deleted = job(projectId, "FAILED");
        Path archive = archive(projectId);
        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var creation = executor.submit(() -> new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).execute(status -> {
                context.getBean(ProjectRepository.class).findByIdForUpdate(projectId).orElseThrow();
                long newJob = job(projectId, "PENDING");
                created.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException("대기가 중단되었습니다.", failure); }
                return newJob;
            }));
            assertTrue(created.await(5, TimeUnit.SECONDS));
            var deletion = executor.submit(() -> { service().delete(deleted); return true; });
            release.countDown();
            long newJob = creation.get(10, TimeUnit.SECONDS);
            assertTrue(deletion.get(10, TimeUnit.SECONDS));
            assertEquals("PENDING", jdbc().queryForObject("SELECT status FROM job WHERE id = ?", String.class, newJob));
        }
        assertTrue(Files.exists(archive));
    }

    @Test void jobDeletionKeepsProjectAndAllowsJobFromStoredMetadata() throws Exception {
        long projectId = project();
        long deleted = job(projectId, "FAILED");
        MetadataAnalysisService metadataAnalysisService = mock(MetadataAnalysisService.class);
        service().delete(deleted);
        when(metadataAnalysisService.getScenes(projectId, "scene.blend")).thenReturn(
                new SceneMetadataResponse(List.of(new SceneMetadataResponse.Scene("Scene", 1, 1)), List.of()));
        JobService jobService = new JobService(context.getBean(JobRepository.class), context.getBean(TaskRepository.class),
                metadataAnalysisService, context.getBean(PlatformTransactionManager.class), context.getBean(ProjectRepository.class), context);
        assertNotNull(jobService.createJob(new CreateJobRequest(projectId, "scene.blend", "Scene", 1, 1)));
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM job", Long.class));
        assertTrue(Files.exists(archive(projectId)));
    }

    @Test void fileFailurePersistsCleanupAcrossRestartAndRetry() throws Exception {
        long projectId = project();
        long jobId = job(projectId, "COMPLETED");
        long attemptId = attempts(jobId);
        IOException failure = new IOException("파일 삭제 실패 검증");
        doThrow(failure).when(context.getBean(JobDeletionStorage.class)).delete("OUTPUT", "attempt-results/" + attemptId);
        assertSame(failure, assertThrows(IOException.class, () -> service().delete(jobId)));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job", Long.class));
        assertTrue(jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class) > 0);
        closeVerifiedContext();
        context = open();
        service().delete(jobId);
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class));
        assertFalse(Files.exists(directory.resolve("outputs/attempt-results/" + attemptId)));
    }

    @Test void databaseFailureRollsBackGraphAndCleanupWithoutDeletingFiles() throws Exception {
        long projectId = project();
        long jobId = job(projectId, "COMPLETED");
        long attemptId = attempts(jobId);
        Path archive = archive(projectId);
        jdbc().execute("CREATE FUNCTION reject_job_delete() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '삭제 실패 검증'; END $$");
        jdbc().execute("CREATE TRIGGER reject_job_delete BEFORE DELETE ON job FOR EACH ROW EXECUTE FUNCTION reject_job_delete()");
        try {
            assertThrows(RuntimeException.class, () -> service().delete(jobId));
            assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM render_output", Long.class));
            assertEquals(2L, jdbc().queryForObject("SELECT count(*) FROM task_attempt", Long.class));
            assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class));
            assertTrue(Files.exists(archive));
            assertTrue(Files.exists(directory.resolve("outputs/attempt-results/" + attemptId + "/result")));
        } finally {
            jdbc().execute("DROP TRIGGER reject_job_delete ON job");
            jdbc().execute("DROP FUNCTION reject_job_delete()");
        }
    }

    @Test void concurrentLastReferencesKeepProjectForReuse() throws Exception {
        long projectId = project();
        Path archive = archive(projectId);
        long first = job(projectId, "CANCELLED");
        long second = job(projectId, "FAILED");
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> { go.await(); service().delete(first); return true; });
            var b = executor.submit(() -> { go.await(); service().delete(second); return true; });
            go.countDown();
            assertTrue(a.get(10, TimeUnit.SECONDS));
            assertTrue(b.get(10, TimeUnit.SECONDS));
        }
        assertTrue(Files.exists(archive));
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM project", Long.class));
    }

    @Test void cleanupDatabaseFailureKeepsListAndRetryAcceptsAlreadyDeletedFiles() throws Exception {
        long projectId = project();
        long jobId = job(projectId, "CANCELLED");
        Path archive = archive(projectId);
        write("outputs/legacy-cleanup-" + jobId);
        jdbc().update("INSERT INTO job_deletion_file(job_id, storage_kind, relative_path) VALUES (?, 'OUTPUT', ?)", jobId, "legacy-cleanup-" + jobId);
        jdbc().execute("CREATE FUNCTION reject_cleanup_delete() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '정리 목록 삭제 실패 검증'; END $$");
        jdbc().execute("CREATE TRIGGER reject_cleanup_delete BEFORE DELETE ON job_deletion_file FOR EACH ROW EXECUTE FUNCTION reject_cleanup_delete()");
        try {
            assertThrows(RuntimeException.class, () -> service().delete(jobId));
            assertTrue(Files.exists(archive));
            assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job", Long.class));
            assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class));
        } finally {
            jdbc().execute("DROP TRIGGER reject_cleanup_delete ON job_deletion_file");
            jdbc().execute("DROP FUNCTION reject_cleanup_delete()");
        }
        service().delete(jobId);
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class));
    }

    @Test void concurrentRepeatedDeletesAreSuccessful() throws Exception {
        long jobId = job(project(), "CANCELLED");
        attempts(jobId);
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { go.await(); service().delete(jobId); return true; });
            var second = executor.submit(() -> { go.await(); service().delete(jobId); return true; });
            go.countDown();
            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertTrue(second.get(10, TimeUnit.SECONDS));
        }
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Long.class));
    }

    @Test void retryAndDeleteRaceAcceptsOnlyOneOperation() throws Exception {
        long projectId = project();
        long jobId = job(projectId, "FAILED");
        jdbc().update("""
                INSERT INTO task(job_id, frame_number, status, execution_round, retry_count, created_at, updated_at)
                VALUES (?, 1, 'FAILED', 1, 3, now(), now())
                """, jobId);
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var deletion = executor.submit(() -> {
                go.await();
                try { service().delete(jobId); return true; }
                catch (BusinessException conflict) { assertEquals("JOB_DELETE_NOT_ALLOWED", conflict.getErrorCode().getCode()); return false; }
            });
            var retry = executor.submit(() -> {
                go.await();
                try { context.getBean(TaskFailureService.class).retry(jobId); return true; }
                catch (BusinessException conflict) { assertEquals("JOB_NOT_FOUND", conflict.getErrorCode().getCode()); return false; }
            });
            go.countDown();
            assertNotEquals(deletion.get(10, TimeUnit.SECONDS), retry.get(10, TimeUnit.SECONDS));
        }
    }
    private UUID transfer(long attemptId, String state) {
        long taskId = jdbc().queryForObject("SELECT task_id FROM task_attempt WHERE id=?", Long.class, attemptId);
        var transfer = new ResultTransfer(UUID.randomUUID(), taskId, attemptId, 1, "b".repeat(64),
                ResultTransfer.Purpose.CANDIDATE, "fixture-bucket", "attempt/" + attemptId + "/" + UUID.randomUUID(),
                100, "EXR", "a".repeat(64), Instant.now());
        transfer.bindMultipartUpload("fixture-upload-" + transfer.getId(), Instant.now());
        if (!"ISSUED".equals(state)) transfer.recordVerification("version-1", "SHA256", "COMPOSITE", "fixture-checksum-2", Instant.now());
        if ("HELD".equals(state)) transfer.hold(Instant.now());
        context.getBean(ResultTransferRepository.class).saveAndFlush(transfer);
        return transfer.getId();
    }

    @ParameterizedTest @ValueSource(strings = {"ISSUED", "VERIFIED", "HELD"})
    void deletionRetainsEveryTransferFieldWithoutSchedulingS3Cleanup(String state) throws Exception {
        long projectId = project(), jobId = job(projectId, "COMPLETED");
        UUID transferId = transfer(attempts(jobId), state);
        String snapshot = jdbc().queryForObject("SELECT to_jsonb(r)::text FROM result_transfer r WHERE id=?", String.class, transferId);
        service().delete(jobId);
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM job WHERE id=?", Long.class, jobId));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, transferId));
        assertTrue(jdbc().queryForObject("SELECT source_snapshot=CAST(? AS jsonb) FROM held_result_transfer WHERE transfer_id=?", Boolean.class, snapshot, transferId));
        var retained = jdbc().queryForMap("SELECT job_id,project_id,state,reason FROM held_result_transfer WHERE transfer_id=?", transferId);
        assertEquals(jobId, retained.get("job_id")); assertEquals(projectId, retained.get("project_id"));
        assertEquals("HELD", retained.get("state")); assertEquals("DOMAIN_DELETION", retained.get("reason"));
        service().delete(jobId); service().cleanupFiles(jobId);
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transferId));
    }

    @Test void deletionFailureRollsBackHandoffAndAllowsSafeRetry() throws Exception {
        long jobId = job(project(), "COMPLETED"), attemptId = attempts(jobId);
        UUID transferId = transfer(attemptId, "VERIFIED");
        String snapshot = jdbc().queryForObject("SELECT to_jsonb(r)::text FROM result_transfer r WHERE id=?", String.class, transferId);
        jdbc().execute("CREATE FUNCTION reject_transfer_attempt_delete() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '검증용 Attempt 삭제 실패'; END $$");
        jdbc().execute("CREATE TRIGGER reject_transfer_attempt_delete BEFORE DELETE ON task_attempt FOR EACH ROW EXECUTE FUNCTION reject_transfer_attempt_delete()");
        try {
            assertThrows(RuntimeException.class, () -> service().delete(jobId));
            assertTrue(jdbc().queryForObject("SELECT to_jsonb(r)=CAST(? AS jsonb) FROM result_transfer r WHERE id=?", Boolean.class, snapshot, transferId));
            assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transferId));
            assertTrue(Files.exists(directory.resolve("outputs/attempt-results/" + attemptId + "/result")));
        } finally {
            jdbc().execute("DROP TRIGGER reject_transfer_attempt_delete ON task_attempt");
            jdbc().execute("DROP FUNCTION reject_transfer_attempt_delete()");
        }
        service().delete(jobId);
        assertTrue(jdbc().queryForObject("SELECT source_snapshot=CAST(? AS jsonb) FROM held_result_transfer WHERE transfer_id=?", Boolean.class, snapshot, transferId));
    }

    @Test void conflictingRetentionCannotOverwriteEvidenceOrLoseLiveTransfer() throws Exception {
        long projectId = project(), jobId = job(projectId, "COMPLETED");
        UUID transferId = transfer(attempts(jobId), "ISSUED");
        jdbc().update("INSERT INTO held_result_transfer(transfer_id,job_id,project_id,source_snapshot,state,reason,held_at) SELECT id,?,?,to_jsonb(r) || jsonb_build_object('object_key','already-owned'),'HELD','DOMAIN_DELETION',now() FROM result_transfer r WHERE id=?", jobId, projectId, transferId);
        assertThrows(RuntimeException.class, () -> service().delete(jobId));
        assertEquals("already-owned", jdbc().queryForObject("SELECT source_snapshot->>'object_key' FROM held_result_transfer WHERE transfer_id=?", String.class, transferId));
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, transferId));
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM job WHERE id=?", Long.class, jobId));
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transferId));
    }

    @Test void concurrentDeletesKeepOneRetentionRecord() throws Exception {
        long jobId = job(project(), "COMPLETED"); UUID transferId = transfer(attempts(jobId), "VERIFIED");
        CountDownLatch go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { go.await(); service().delete(jobId); return true; });
            var second = executor.submit(() -> { go.await(); service().delete(jobId); return true; });
            go.countDown(); assertTrue(first.get(10, TimeUnit.SECONDS)); assertTrue(second.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transferId));
    }

    @Test void projectDeletionKeepsDetachedTransferEvidence() throws Exception {
        long projectId = project(), jobId = job(projectId, "COMPLETED");
        UUID transferId = transfer(attempts(jobId), "HELD");
        var projectDeletionService = context.getBean(ProjectDeletionService.class);
        assertTrue(projectDeletionService.request(projectId)); projectDeletionService.progress(projectId);
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM project WHERE id=?", Long.class, projectId));
        assertEquals(projectId, jdbc().queryForObject("SELECT project_id FROM held_result_transfer WHERE transfer_id=?", Long.class, transferId));
        assertEquals("version-1", jdbc().queryForObject("SELECT source_snapshot->>'version_id' FROM held_result_transfer WHERE transfer_id=?", String.class, transferId));
    }

    @Test void unfinishedStopCannotDetachTransferOwnership() throws Exception {
        long jobId = job(project(), "COMPLETED"), attemptId = attempts(jobId);
        UUID transferId = transfer(attemptId, "VERIFIED");
        jdbc().update("UPDATE task_attempt SET stop_requested_at=now(),stop_reason='RESULT_SUPERSEDED' WHERE id=?", attemptId);
        assertEquals("JOB_EXECUTION_STOP_PENDING", assertThrows(BusinessException.class,
                () -> service().delete(jobId)).getErrorCode().getCode());
        assertEquals(1L, jdbc().queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, transferId));
        assertEquals(0L, jdbc().queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transferId));
    }

}
