package io.rendergrid.server.output;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.MultipartStatusRequest;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.dto.MultipartTransferResponse.PartUrl;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.entity.ResultTransfer.MultipartOperation;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.output.repository.MultipartReceiptRepository;
import io.rendergrid.server.domain.output.service.ResultTransferMultipartService;
import io.rendergrid.server.domain.output.service.ResultTransferPutService;
import io.rendergrid.server.domain.output.service.S3MultipartGateway;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import java.net.URI;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import io.rendergrid.server.domain.output.model.MultipartEvidence;

class MultipartServiceTest {
    ResultTransferRepository repository;ResultTransferPutService authorization;S3MultipartGateway gateway;S3PutGateway put;
    ResultTransferMultipartService service;Map<UUID,ResultTransfer> records;AtomicBoolean allowed;
    @BeforeEach @SuppressWarnings("unchecked") void setup(){
        repository=mock(ResultTransferRepository.class);authorization=mock(ResultTransferPutService.class);gateway=mock(S3MultipartGateway.class);put=mock(S3PutGateway.class);
        var pg=mock(ProjectRepository.class);var jobs=mock(JobRepository.class);var tasks=mock(TaskRepository.class);
        ObjectProvider<S3PutGateway> pp=mock(ObjectProvider.class);ObjectProvider<S3MultipartGateway> mp=mock(ObjectProvider.class);
        when(pp.getObject()).thenReturn(put);when(pp.getIfAvailable()).thenReturn(put);when(mp.getIfAvailable()).thenReturn(gateway);
        records=new ConcurrentHashMap<>();allowed=new AtomicBoolean(true);var source=mock(TaskAttempt.class);when(source.getTaskId()).thenReturn(1L);
        var task=mock(Task.class);when(task.getJobId()).thenReturn(3L);when(tasks.findById(1L)).thenReturn(Optional.of(task));when(jobs.findProjectId(3L)).thenReturn(Optional.of(4L));
        when(put.targetFingerprint()).thenReturn("e".repeat(64));
        when(authorization.requireTransferSource(anyLong(),any(),any(),any())).thenAnswer(call->{
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            if(!allowed.get() || !Long.valueOf(7).equals(call.getArgument(1)))throw new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID);return source;
        });
        when(repository.findByAttemptIdAndPurposeAndUploadMode(anyLong(),any(),any())).thenAnswer(call->records.values().stream().toList());
        when(repository.saveAndFlush(any())).thenAnswer(call->{ResultTransfer t=call.getArgument(0);records.put(t.getId(),t);return t;});
        when(repository.findById(any())).thenAnswer(call->Optional.ofNullable(records.get(call.getArgument(0))));
        when(repository.findVerificationMetadata(any(),anyLong())).thenAnswer(call->records.containsKey(call.getArgument(0))?Optional.of(MultipartPlanTest.plan().metadata()):Optional.empty());
        when(gateway.create(any())).thenAnswer(call->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());return "upload";});
        when(gateway.partUrl(any(),any())).thenAnswer(call->{var p=(MultipartTransferRequest.Part)call.getArgument(1);return new PartUrl(p.partNumber(),p.size(),p.sha256(),URI.create("http://127.0.0.1/test-only"),Map.of(),MultipartPlanTest.NOW.plusSeconds(30));});
        service=new ResultTransferMultipartService(repository,mock(MultipartReceiptRepository.class),authorization,pg,jobs,tasks,pp,mp,
            new S3PutProperties(true,URI.create("http://127.0.0.1"),"us-east-1","bucket","fixture","fixture",Duration.ofSeconds(30),16*1024*1024),Clock.fixed(MultipartPlanTest.NOW,ZoneOffset.UTC),new SerialTestTransactionManager());
    }
    @Test void create_retry_reuses_upload_and_plan(){
        var first=service.create(2,7L,null,MultipartPlanTest.plan());var next=service.create(2,7L,null,MultipartPlanTest.plan());
        assertEquals(first.transferId(),next.transferId());assertEquals(1,records.size());verify(gateway,times(1)).create(any());
        assertEquals(2,first.parts().size());assertFalse(first.toString().contains("127.0.0.1"));
        assertEquals(MultipartPlanTest.plan(),JsonMapper.builder().build().readValue(records.values().iterator().next().getMultipartPlan(),MultipartTransferRequest.class));
    }
    @Test void wrong_worker_and_changed_plan_do_not_call_storage(){
        assertThrows(BusinessException.class,()->service.create(2,99L,null,MultipartPlanTest.plan()));verify(gateway,never()).create(any());
        var first=service.create(2,7L,null,MultipartPlanTest.plan());
        var changed=new MultipartTransferRequest(MultipartPlanTest.plan().metadata(),List.of(new MultipartTransferRequest.Part(1,5*1024*1024,"f".repeat(64)),MultipartPlanTest.plan().parts().get(1)));
        assertThrows(BusinessException.class,()->service.create(2,7L,null,changed));verify(gateway,times(1)).create(any());
    }
    @Test void create_outcome_unknown_is_held_and_not_automatically_recreated(){
        when(gateway.create(any())).thenThrow(new IllegalStateException("대역 응답 유실"));
        assertThrows(BusinessException.class,()->service.create(2,7L,null,MultipartPlanTest.plan()));
        var transfer=records.values().iterator().next();assertEquals(ResultTransfer.State.HELD,transfer.getState());assertNull(transfer.getMultipartUploadId());
        assertThrows(BusinessException.class,()->service.create(2,7L,null,MultipartPlanTest.plan()));verify(gateway,times(1)).create(any());
    }
    @Test void authority_revoked_after_create_keeps_receipt_without_urls(){
        when(gateway.create(any())).thenAnswer(call->{allowed.set(false);return "late-upload";});
        assertThrows(BusinessException.class,()->service.create(2,7L,null,MultipartPlanTest.plan()));
        var transfer=records.values().iterator().next();assertEquals(ResultTransfer.State.HELD,transfer.getState());assertEquals("late-upload",transfer.getMultipartUploadId());verify(gateway,never()).partUrl(any(),any());
    }
    @Test void concurrent_create_does_not_send_second_request()throws Exception {
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        when(gateway.create(any())).thenAnswer(call->{entered.countDown();assertTrue(release.await(5,TimeUnit.SECONDS));return "upload";});
        try(var executor=Executors.newSingleThreadExecutor()){
            var future=executor.submit(()->service.create(2,7L,null,MultipartPlanTest.plan()));
            try{assertTrue(entered.await(5,TimeUnit.SECONDS));assertThrows(BusinessException.class,()->service.create(2,7L,null,MultipartPlanTest.plan()));}
            finally{release.countDown();}
            assertEquals("ISSUED",future.get(5,TimeUnit.SECONDS).state());
        }
        verify(gateway,times(1)).create(any());assertEquals(1,records.size());
    }
    private void successfulComplete(){
        when(gateway.list(any())).thenAnswer(call->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());ResultTransfer t=call.getArgument(0);
            return ListPartsResponse.builder().bucket(t.getBucket()).key(t.getObjectKey()).uploadId("upload").parts(
                Part.builder().partNumber(1).size(5L*1024*1024).eTag("one").build(),Part.builder().partNumber(2).size(1024L*1024).eTag("two").build()).build();});
        when(gateway.complete(any(),any(),any())).thenAnswer(call->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return CompleteMultipartUploadResponse.builder().versionId("v1").checksumType("COMPOSITE").checksumSHA256(MultipartEvidence.composite(MultipartPlanTest.plan())).build();});
        when(put.headVersion(anyString(),anyString(),anyString())).thenAnswer(call->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals("v1",call.getArgument(2));return HeadObjectResponse.builder().versionId("v1").checksumType("COMPOSITE").checksumSHA256(MultipartEvidence.composite(MultipartPlanTest.plan())).contentLength(6L*1024*1024).build();});
    }
    private String workerTarget(UUID id)throws Exception{
        String target="http://127.0.0.1/bucket/"+records.get(id).getObjectKey();return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(target.getBytes(StandardCharsets.UTF_8)));
    }
    @Test void status_returns_verified_binding_without_write_or_storage_call()throws Exception{
        successfulComplete();var created=service.create(2,7L,null,MultipartPlanTest.plan());service.complete(2,created.transferId(),7L,null,MultipartPlanTest.manifest());
        var transfer=records.get(created.transferId());var time=transfer.getUpdatedAt();var version=transfer.getRowVersion();clearInvocations(gateway,put,repository);
        var request=new MultipartStatusRequest("upload",workerTarget(created.transferId()),MultipartPlanTest.plan(),MultipartPlanTest.manifest());
        var response=service.status(2,created.transferId(),7L,request);assertEquals(request,response.binding());assertEquals("v1",response.verification().versionId());assertTrue(response.verification().parts().isEmpty());
        assertEquals(time,transfer.getUpdatedAt());assertEquals(version,transfer.getRowVersion());verify(repository,never()).saveAndFlush(any());verifyNoInteractions(gateway);verify(put,never()).headVersion(anyString(),anyString(),anyString());verify(put,never()).requireVersioning();
    }
    @Test void status_rejects_unknown_unverified_binding_and_revoked_owner_without_storage()throws Exception{
        var created=service.create(2,7L,null,MultipartPlanTest.plan());var valid=new MultipartStatusRequest("upload",workerTarget(created.transferId()),MultipartPlanTest.plan(),MultipartPlanTest.manifest());clearInvocations(gateway,put,repository);
        assertThrows(BusinessException.class,()->service.status(2,created.transferId(),7L,valid));
        assertThrows(BusinessException.class,()->service.status(2,created.transferId(),99L,valid));assertThrows(BusinessException.class,()->service.status(2,UUID.randomUUID(),7L,valid));
        allowed.set(false);assertThrows(BusinessException.class,()->service.status(2,created.transferId(),7L,valid));verifyNoInteractions(gateway);verify(repository,never()).saveAndFlush(any());
    }
    @Test void status_rejects_stale_input_round_sha_and_candidate_without_mutation()throws Exception{
        successfulComplete();var created=service.create(2,7L,null,MultipartPlanTest.plan());service.complete(2,created.transferId(),7L,null,MultipartPlanTest.manifest());var transfer=records.get(created.transferId());var time=transfer.getUpdatedAt();var original=MultipartPlanTest.plan().metadata();clearInvocations(gateway,repository);
        for(var metadata:List.of(new ResultTransferPutRequest(original.purpose(),"f".repeat(64),original.executionRound(),original.fileFormat(),original.fileSize(),original.sha256()),new ResultTransferPutRequest(original.purpose(),original.inputFingerprint(),2,original.fileFormat(),original.fileSize(),original.sha256()),new ResultTransferPutRequest(original.purpose(),original.inputFingerprint(),original.executionRound(),original.fileFormat(),original.fileSize(),"f".repeat(64)),new ResultTransferPutRequest(ResultTransfer.Purpose.CANDIDATE,original.inputFingerprint(),original.executionRound(),original.fileFormat(),original.fileSize(),original.sha256()))){
            var request=new MultipartStatusRequest("upload",workerTarget(created.transferId()),new MultipartTransferRequest(metadata,MultipartPlanTest.plan().parts()),MultipartPlanTest.manifest());assertThrows(BusinessException.class,()->service.status(2,created.transferId(),7L,request));
        }assertEquals(time,transfer.getUpdatedAt());verifyNoInteractions(gateway);verify(repository,never()).saveAndFlush(any());
    }
    @Test void status_rejects_changed_manifest_upload_and_target_while_preserving_proof()throws Exception{
        successfulComplete();var created=service.create(2,7L,null,MultipartPlanTest.plan());service.complete(2,created.transferId(),7L,null,MultipartPlanTest.manifest());var transfer=records.get(created.transferId());var time=transfer.getUpdatedAt();clearInvocations(gateway,put,repository);
        var changed=new MultipartCompletionRequest(List.of(new MultipartCompletionRequest.Part(1,5L*1024*1024,"a".repeat(64),"wrong"),MultipartPlanTest.manifest().parts().get(1)));
        for(var request:List.of(new MultipartStatusRequest("other",workerTarget(created.transferId()),MultipartPlanTest.plan(),MultipartPlanTest.manifest()),new MultipartStatusRequest("upload","f".repeat(64),MultipartPlanTest.plan(),MultipartPlanTest.manifest()),new MultipartStatusRequest("upload",workerTarget(created.transferId()),MultipartPlanTest.plan(),changed)))assertThrows(BusinessException.class,()->service.status(2,created.transferId(),7L,request));
        assertEquals(time,transfer.getUpdatedAt());verifyNoInteractions(gateway);verify(repository,never()).saveAndFlush(any());
    }
    @Test void complete_records_exact_evidence_and_duplicate_does_not_repeat_sdk(){
        successfulComplete();var created=service.create(2,7L,null,MultipartPlanTest.plan());
        var first=service.complete(2,created.transferId(),7L,null,MultipartPlanTest.manifest());var transfer=records.get(created.transferId());var updated=transfer.getUpdatedAt();
        assertEquals("VERIFIED",first.state());assertEquals("v1",first.versionId());
        service.complete(2,created.transferId(),7L,null,MultipartPlanTest.manifest());assertEquals(updated,transfer.getUpdatedAt());
        verify(gateway,times(1)).complete(any(),any(),any());verify(put,times(1)).headVersion(anyString(),anyString(),eq("v1"));
        assertThrows(BusinessException.class,()->service.abort(2,created.transferId(),7L,null));verify(gateway,never()).abort(any());
    }
    @Test void missing_complete_version_is_held_without_latest_head(){
        successfulComplete();when(gateway.complete(any(),any(),any())).thenReturn(CompleteMultipartUploadResponse.builder().checksumType("COMPOSITE").checksumSHA256(MultipartEvidence.composite(MultipartPlanTest.plan())).build());
        var created=service.create(2,7L,null,MultipartPlanTest.plan());
        assertThrows(BusinessException.class,()->service.complete(2,created.transferId(),7L,null,MultipartPlanTest.manifest()));
        assertEquals(ResultTransfer.State.HELD,records.get(created.transferId()).getState());verify(put,never()).headVersion(anyString(),anyString(),anyString());
    }
    @Test void abort_is_server_only_idempotent_and_outside_tx(){
        var created=service.create(2,7L,null,MultipartPlanTest.plan());
        doAnswer(call->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());return null;}).when(gateway).abort(any());
        assertEquals("ABORTED",service.abort(2,created.transferId(),7L,null).operation());
        assertEquals("HELD",service.abort(2,created.transferId(),7L,null).state());verify(gateway,times(1)).abort(any());
    }
    @Test void late_projection_rejects_extra_fields_and_oversize_before_sql(){
        var jdbc=mock(JdbcTemplate.class);var receipts=new MultipartReceiptRepository(jdbc);
        assertThrows(IllegalArgumentException.class,()->receipts.retain(UUID.randomUUID(),"b","k","CREATING","{\"url\":\"private\"}"));
        assertThrows(IllegalArgumentException.class,()->receipts.retain(UUID.randomUUID(),"b","k","CREATING","x".repeat(65537)));verifyNoInteractions(jdbc);
    }
    /** 실제 PG 잠금 증거가 아닌 단위용 직렬 트랜잭션 대역이다. */
    static class SerialTestTransactionManager extends AbstractPlatformTransactionManager {
        private final ReentrantLock lock=new ReentrantLock();
        @Override protected Object doGetTransaction(){return new Object();}
        @Override protected void doBegin(Object transaction,TransactionDefinition definition){lock.lock();}
        @Override protected void doCommit(DefaultTransactionStatus status){}
        @Override protected void doRollback(DefaultTransactionStatus status){}
        @Override protected void doCleanupAfterCompletion(Object transaction){lock.unlock();}
    }
}
