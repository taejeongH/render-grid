package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.output.service.ResultTransferFinalizeService;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.time.Clock;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResultTransferFinalizeServiceTest {
    @Test void disabledModeTouchesNeitherDomainNorStorage() {
        var projects=mock(ProjectRepository.class);var jobs=mock(JobRepository.class);var attempts=mock(TaskAttemptRepository.class);
        var tasks=mock(TaskRepository.class);var transfers=mock(ResultTransferRepository.class);var outputs=mock(OutputService.class);
        @SuppressWarnings("unchecked") ObjectProvider<S3PutGateway> provider=mock(ObjectProvider.class);
        var gateway=mock(S3PutGateway.class);when(provider.getIfAvailable()).thenReturn(gateway);
        var service=new ResultTransferFinalizeService(projects,jobs,attempts,tasks,transfers,outputs,mock(ResultCandidateService.class),
                new S3PutProperties(false,null,null,null,null,null,null,0),provider,Clock.systemUTC());
        assertEquals(OutputErrorCode.RESULT_TRANSFER_DISABLED,
                assertThrows(BusinessException.class,()->service.finalizeNormal(1,UUID.randomUUID(),2)).getErrorCode());
        verifyNoInteractions(projects,jobs,attempts,tasks,transfers,outputs,gateway);
    }

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final String TARGET = "e".repeat(64);

    /** 저장소와 DB만 대체하고 후보의 실제 상태 판단과 전이는 그대로 호출한다. */
    private static final class Fixture {
        final ProjectRepository projectRepository = mock(ProjectRepository.class);
        final JobRepository jobRepository = mock(JobRepository.class);
        final TaskAttemptRepository taskAttemptRepository = mock(TaskAttemptRepository.class);
        final TaskRepository taskRepository = mock(TaskRepository.class);
        final ResultTransferRepository resultTransferRepository = mock(ResultTransferRepository.class);
        final RenderOutputRepository renderOutputRepository = mock(RenderOutputRepository.class);
        final OutputService outputService = mock(OutputService.class);
        final OutputStorage outputStorage = mock(OutputStorage.class);
        final JobService jobService = mock(JobService.class);
        final S3PutGateway gateway = mock(S3PutGateway.class);
        final Project project = new Project("project","archive",NOW);
        final Job job = new Job(1L,"scene.blend","Scene",1,1,JobStatus.RUNNING,NOW,NOW,null);
        final Task task = new Task(10L,1,TaskStatus.RUNNING,1,1,31L,NOW,NOW);
        final TaskAttempt source = attempt(30L,1L,AttemptStatus.EXPIRED);
        final TaskAttempt replacement = attempt(31L,2L,AttemptStatus.RUNNING);
        final String secret = RecoveryCredential.issue();
        final String wholeSha = RecoveryCredential.hash("png");
        final ResultTransferFinalizeService service;
        final ResultTransfer transfer;

        Fixture(ResultTransfer.Purpose purpose, boolean multipart) {
            ReflectionTestUtils.setField(job,"id",10L);ReflectionTestUtils.setField(task,"id",20L);
            source.initializeRecovery(RecoveryCredential.hash(secret),RecoveryCredential.fingerprint(job,task));
            source.recordPhysicalStop(NOW);
            when(taskAttemptRepository.findJobIds(List.of(30L))).thenReturn(List.of(10L));
            when(jobRepository.findProjectId(10L)).thenReturn(Optional.of(1L));
            when(projectRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(project));
            when(jobRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(job));
            when(taskAttemptRepository.findById(30L)).thenReturn(Optional.of(source));
            when(taskRepository.findById(20L)).thenReturn(Optional.of(task));
            when(taskAttemptRepository.findByTaskIdAndExecutionRound(20L,1)).thenReturn(List.of(source,replacement));
            when(gateway.targetFingerprint()).thenReturn(TARGET);
            @SuppressWarnings("unchecked") ObjectProvider<S3PutGateway> provider=mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(gateway);
            var resultCandidateService=new ResultCandidateService(jobRepository,taskRepository,taskAttemptRepository,renderOutputRepository,
                    outputStorage,jobService,Clock.fixed(NOW,ZoneOffset.UTC),mock(PlatformTransactionManager.class));
            service=new ResultTransferFinalizeService(projectRepository,jobRepository,taskAttemptRepository,taskRepository,
                    resultTransferRepository,outputService,resultCandidateService,
                    new S3PutProperties(true,URI.create("http://storage.invalid"),"test","bucket","key","secret",Duration.ofSeconds(60),100),
                    provider,Clock.fixed(NOW,ZoneOffset.UTC));
            transfer=transfer(purpose,multipart,UUID.randomUUID(),"key","v1");
            when(resultTransferRepository.findById(transfer.getId())).thenReturn(Optional.of(transfer));
        }

        private static TaskAttempt attempt(long id,long workerId,AttemptStatus status) {
            var attempt=new TaskAttempt(20L,workerId,1,(int)(id-29),status,NOW.minusSeconds(1),NOW.minusSeconds(60),NOW.minusSeconds(50),null,null,null);
            ReflectionTestUtils.setField(attempt,"id",id);return attempt;
        }

        ResultTransfer transfer(ResultTransfer.Purpose purpose,boolean multipart,UUID id,String key,String version) {
            var transfer=new ResultTransfer(id,20,30,1,source.getInputFingerprint(),purpose,"bucket",key,3,"PNG",wholeSha,NOW);
            if(!multipart){
                transfer.recordPutAuthorization(TARGET,NOW.plusSeconds(60),NOW);
                transfer.recordAuthorizedPutVerification(version,MultipartEvidence.base64(wholeSha),NOW);return transfer;
            }
            var plan=new MultipartTransferRequest(new ResultTransferPutRequest(purpose,source.getInputFingerprint(),1,"PNG",3,wholeSha),
                    List.of(new MultipartTransferRequest.Part(1,3,"c".repeat(64))));
            var manifest=new MultipartCompletionRequest(List.of(new MultipartCompletionRequest.Part(1,3,"c".repeat(64),"one")));
            var json=JsonMapper.builder().build();
            var part=new LinkedHashMap<String,Object>();part.put("partNumber",1);part.put("size",3);part.put("etag","one");part.put("checksumSHA256",null);
            var receipt=new LinkedHashMap<String,Object>();receipt.put("operation","COMPLETE");receipt.put("uploadId","upload");receipt.put("versionId",version);
            receipt.put("checksumType","COMPOSITE");receipt.put("checksum",MultipartEvidence.composite(plan));receipt.put("listParts",List.of(part));
            transfer.reserveMultipart(json.writeValueAsString(plan),TARGET,NOW.plusSeconds(60),NOW);transfer.multipartCreated("upload",NOW);
            transfer.reserveMultipartOperation(ResultTransfer.MultipartOperation.COMPLETING,json.writeValueAsString(manifest),NOW);
            transfer.completeMultipartEvidence(version,MultipartEvidence.composite(plan),json.writeValueAsString(receipt),NOW);return transfer;
        }

        ResultCandidateService.Decision finalizeCandidate(){return service.finalizeCandidate(30,transfer.getId(),secret);}

        void assertNoAdoption(){assertNoAdoption(TaskStatus.RUNNING);}
        void assertNoAdoption(TaskStatus expectedStatus){
            verify(renderOutputRepository,never()).save(any());verifyNoInteractions(jobService,outputStorage,outputService);
            assertNull(replacement.getStopRequestedAt());assertEquals(expectedStatus,task.getStatus());
            verify(resultTransferRepository,never()).save(any());
        }
    }

    @Test void candidateMultipartUsesExistingAdoptionAndExactReplayWithoutStorageIo(){
        var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);
        assertEquals("ACCEPTED",fixture.finalizeCandidate().status());
        var captor=ArgumentCaptor.forClass(RenderOutput.class);verify(fixture.renderOutputRepository).save(captor.capture());
        var order=inOrder(fixture.projectRepository,fixture.jobRepository,fixture.resultTransferRepository,fixture.renderOutputRepository);
        order.verify(fixture.projectRepository).findByIdForUpdate(1L);
        order.verify(fixture.jobRepository).findByIdForUpdate(10L);
        order.verify(fixture.resultTransferRepository).findById(fixture.transfer.getId());
        order.verify(fixture.jobRepository).findByIdForUpdate(10L);
        order.verify(fixture.renderOutputRepository).save(any());
        var output=captor.getValue();assertEquals(fixture.wholeSha,output.getSha256());
        assertEquals(ResultTransfer.VerificationProof.TRUSTED_WORKER_MULTIPART,output.getVerificationProof());
        assertEquals("COMPOSITE",output.getStorageChecksumType());assertNotEquals(MultipartEvidence.base64(output.getSha256()),output.getStorageChecksumValue());
        assertEquals(TaskStatus.COMPLETED,fixture.task.getStatus());assertEquals(31L,fixture.task.getCurrentAttemptId());
        assertEquals(AttemptStatus.EXPIRED,fixture.source.getStatus());assertEquals(NOW.minusSeconds(1),fixture.source.getLeaseExpiresAt());
        assertEquals(NOW,fixture.replacement.getStopRequestedAt());assertNull(fixture.replacement.getStopConfirmedAt());
        when(fixture.renderOutputRepository.findByTaskId(20L)).thenReturn(Optional.of(output));
        assertEquals("ACCEPTED",fixture.finalizeCandidate().status());assertEquals(NOW,output.getAdoptedAt());
        verify(fixture.renderOutputRepository,times(1)).save(any());verify(fixture.jobService,times(1)).aggregateJobStatus(10L);
        verifyNoInteractions(fixture.outputStorage,fixture.outputService);verify(fixture.gateway,times(2)).targetFingerprint();verifyNoMoreInteractions(fixture.gateway);
        verify(fixture.resultTransferRepository,never()).save(any());
    }

    @Test void candidateReplayRejectsDifferentVersionKeyOrTransfer(){
        for(String difference:List.of("version","key","transfer")){
            var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);
            var stored=RenderOutput.verifiedCandidateMultipartS3(fixture.transfer,NOW);
            when(fixture.renderOutputRepository.findByTaskId(20L)).thenReturn(Optional.of(stored));
            var changed=fixture.transfer(ResultTransfer.Purpose.CANDIDATE,true,
                    difference.equals("transfer")?UUID.randomUUID():fixture.transfer.getId(),difference.equals("key")?"other":"key",difference.equals("version")?"v2":"v1");
            when(fixture.resultTransferRepository.findById(changed.getId())).thenReturn(Optional.of(changed));
            var failure=assertThrows(BusinessException.class,()->fixture.service.finalizeCandidate(30,changed.getId(),fixture.secret));
            assertEquals(OutputErrorCode.OUTPUT_CONFLICT,failure.getErrorCode());fixture.assertNoAdoption();
        }
    }

    @Test void otherCompletedOutputWinsWithoutStoppingReplacement(){
        var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);
        ReflectionTestUtils.setField(fixture.task,"status",TaskStatus.COMPLETED);
        ReflectionTestUtils.setField(fixture.job,"status",JobStatus.COMPLETED);
        when(fixture.renderOutputRepository.findByTaskId(20L)).thenReturn(Optional.of(new RenderOutput(20L,31L,"existing","PNG",3,NOW)));
        assertEquals("ALREADY_COMPLETED",fixture.finalizeCandidate().status());fixture.assertNoAdoption(TaskStatus.COMPLETED);
    }

    @Test void cancellationAndChangedRoundKeepExistingDispositions(){
        for(JobStatus status:List.of(JobStatus.CANCELLING,JobStatus.CANCELLED)){
            var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);ReflectionTestUtils.setField(fixture.job,"status",status);
            assertEquals("CANCELLED",fixture.finalizeCandidate().status());fixture.assertNoAdoption();
        }
        var cancelledTask=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);ReflectionTestUtils.setField(cancelledTask.task,"status",TaskStatus.CANCELLED);
        assertEquals("CANCELLED",cancelledTask.finalizeCandidate().status());cancelledTask.assertNoAdoption(TaskStatus.CANCELLED);
        for(String changed:List.of("task","source")){
            var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);
            ReflectionTestUtils.setField(changed.equals("task")?fixture.task:fixture.source,"executionRound",2);
            assertEquals("ROUND_CHANGED",fixture.finalizeCandidate().status());fixture.assertNoAdoption();
        }
    }

    @Test void candidateRequiresOriginalRecoverySecretPhysicalStopAndInput(){
        for(String mismatch:List.of("secret","stop","input")){
            var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);
            if(mismatch.equals("stop"))ReflectionTestUtils.setField(fixture.source,"executionStoppedAt",null);
            if(mismatch.equals("input"))ReflectionTestUtils.setField(fixture.source,"inputFingerprint","f".repeat(64));
            assertThrows(BusinessException.class,()->fixture.service.finalizeCandidate(30,fixture.transfer.getId(),mismatch.equals("secret")?"wrong":fixture.secret));
            fixture.assertNoAdoption();
        }
    }

    @Test void candidateTransferIdentityPurposeAndStorageBindingsFailClosed(){
        var badValues=new LinkedHashMap<String,Object>();
        badValues.put("id",UUID.randomUUID());badValues.put("attemptId",99L);badValues.put("taskId",99L);
        badValues.put("purpose",ResultTransfer.Purpose.NORMAL);badValues.put("bucket","other");badValues.put("storageTargetFingerprint","f".repeat(64));
        for(var entry:badValues.entrySet()){
            var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);var requestedId=fixture.transfer.getId();
            ReflectionTestUtils.setField(fixture.transfer,entry.getKey(),entry.getValue());
            assertThrows(BusinessException.class,()->fixture.service.finalizeCandidate(30,requestedId,fixture.secret),entry.getKey());fixture.assertNoAdoption();
        }
        var missing=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);
        when(missing.resultTransferRepository.findById(missing.transfer.getId())).thenReturn(Optional.empty());
        assertThrows(BusinessException.class,missing::finalizeCandidate);missing.assertNoAdoption();
    }

    @Test void missingUnknownOrIncompleteCandidateEvidenceIsPreservedWithoutAdoption(){
        for(String field:List.of("multipartReceipt","multipartPlan","multipartCompletionManifest","versionId","state","multipartOperation")){
            var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);
            Object bad=switch(field){case "state"->ResultTransfer.State.HELD;case "multipartOperation"->ResultTransfer.MultipartOperation.COMPLETING;default->"UNKNOWN";};
            ReflectionTestUtils.setField(fixture.transfer,field,bad);var updatedAt=fixture.transfer.getUpdatedAt();
            var failure=assertThrows(BusinessException.class,fixture::finalizeCandidate,field);
            assertEquals(OutputErrorCode.OUTPUT_CONFLICT,failure.getErrorCode());fixture.assertNoAdoption();
            assertEquals(bad,ReflectionTestUtils.getField(fixture.transfer,field));assertEquals(updatedAt,fixture.transfer.getUpdatedAt());
        }
    }

    @Test void deletingProjectNeverReachesAdoption(){
        var fixture=new Fixture(ResultTransfer.Purpose.CANDIDATE,true);fixture.project.requestDeletion(NOW);
        assertThrows(BusinessException.class,fixture::finalizeCandidate);fixture.assertNoAdoption();
        verify(fixture.resultTransferRepository,never()).findById(any());
    }

    @Test void singlePutCandidateAndNormalPutOrMultipartKeepTheirExistingRoutes(){
        var candidate=new Fixture(ResultTransfer.Purpose.CANDIDATE,false);
        assertEquals("ACCEPTED",candidate.finalizeCandidate().status());
        verify(candidate.renderOutputRepository).save(argThat(output->output.getVerificationProof()==ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT));
        verifyNoInteractions(candidate.outputStorage,candidate.outputService);
        for(boolean multipart:List.of(false,true)){
            var normal=new Fixture(ResultTransfer.Purpose.NORMAL,multipart);ReflectionTestUtils.setField(normal.task,"currentAttemptId",30L);
            normal.service.finalizeNormal(30,normal.transfer.getId(),1);
            verify(normal.outputService).completeVerifiedS3(eq(30L),eq(1L),argThat(output->output.getAdoptedAt()==null
                    &&output.getVerificationProof()==(multipart?ResultTransfer.VerificationProof.TRUSTED_WORKER_MULTIPART:ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT)));
            verifyNoInteractions(normal.renderOutputRepository,normal.jobService,normal.outputStorage);
            assertNull(normal.replacement.getStopRequestedAt());
        }
    }
}
