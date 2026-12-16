package io.rendergrid.server.output;

import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 영속 근거를 독립 교체한 부정 fixture다. 실제 저장소나 권한 검사 대역을 성공으로 해석하지 않는다. */
class MultipartOutputProofTest {
    static ResultTransfer verified(){return verified(ResultTransfer.Purpose.NORMAL);}
    static ResultTransfer verified(ResultTransfer.Purpose purpose){
        var json=JsonMapper.builder().build();var metadata=MultipartPlanTest.plan().metadata();
        var plan=new MultipartTransferRequest(new ResultTransferPutRequest(purpose,metadata.inputFingerprint(),metadata.executionRound(),metadata.fileFormat(),metadata.fileSize(),metadata.sha256()),MultipartPlanTest.plan().parts());
        var manifest=MultipartPlanTest.manifest();
        var transfer=new ResultTransfer(UUID.randomUUID(),1,2,metadata.executionRound(),metadata.inputFingerprint(),purpose,"bucket","key",metadata.fileSize(),metadata.fileFormat(),metadata.sha256(),MultipartPlanTest.NOW);
        var parts=manifest.parts().stream().map(p->{var row=new LinkedHashMap<String,Object>();row.put("partNumber",p.partNumber());row.put("size",p.size());row.put("etag",p.etag());row.put("checksumSHA256",null);return row;}).toList();
        var receipt=new LinkedHashMap<String,Object>();receipt.put("operation","COMPLETE");receipt.put("uploadId","upload");receipt.put("versionId","v1");receipt.put("checksumType","COMPOSITE");receipt.put("checksum",MultipartEvidence.composite(plan));receipt.put("listParts",parts);
        transfer.reserveMultipart(json.writeValueAsString(plan),"e".repeat(64),MultipartPlanTest.NOW.plusSeconds(30),MultipartPlanTest.NOW);transfer.multipartCreated("upload",MultipartPlanTest.NOW);
        transfer.reserveMultipartOperation(ResultTransfer.MultipartOperation.COMPLETING,json.writeValueAsString(manifest),MultipartPlanTest.NOW);
        transfer.completeMultipartEvidence("v1",MultipartEvidence.composite(plan),json.writeValueAsString(receipt),MultipartPlanTest.NOW);return transfer;
    }
    @Test void composite_and_worker_whole_sha_have_distinct_proof_origin(){
        var transfer=verified();var output=RenderOutput.verifiedMultipartS3(transfer,MultipartPlanTest.NOW);
        assertEquals(ResultTransfer.VerificationProof.STORAGE_CHECKSUM,transfer.getVerificationProof());
        assertEquals(ResultTransfer.VerificationProof.TRUSTED_WORKER_MULTIPART,output.getVerificationProof());
        assertEquals(transfer.getWorkerWholeSha256(),output.getSha256());assertEquals("COMPOSITE",output.getStorageChecksumType());assertNotEquals(MultipartEvidence.base64(output.getSha256()),output.getStorageChecksumValue());
        assertNull(output.getStoragePath());assertEquals("v1",output.locator().versionId());assertTrue(output.sameS3Identity(RenderOutput.verifiedMultipartS3(transfer,MultipartPlanTest.NOW.plusSeconds(1))));
        assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedS3(transfer,MultipartPlanTest.NOW));
    }
    @Test void candidate_and_held_are_not_normal_multipart_outputs(){
        var candidate=verified();ReflectionTestUtils.setField(candidate,"purpose",ResultTransfer.Purpose.CANDIDATE);
        assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedMultipartS3(candidate,MultipartPlanTest.NOW));
        var held=verified();held.hold(MultipartPlanTest.NOW);assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedMultipartS3(held,MultipartPlanTest.NOW));
    }
    @Test void metadata_version_size_whole_hash_and_composite_mismatches_are_rejected(){
        for(String field:List.of("versionId","expectedSize","workerWholeSha256","storageChecksumValue","multipartUploadId","storageChecksumType","storageChecksumAlgorithm")){
            var transfer=verified();Object bad=switch(field){case "expectedSize"->1L;case "workerWholeSha256"->"f".repeat(64);default->"different";};ReflectionTestUtils.setField(transfer,field,bad);
            assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedMultipartS3(transfer,MultipartPlanTest.NOW),field);
        }
    }
    @Test void missing_plan_manifest_or_complete_receipt_cannot_be_promoted(){
        for(String field:List.of("multipartPlan","multipartCompletionManifest","multipartReceipt")){
            var transfer=verified();ReflectionTestUtils.setField(transfer,field,"{}");assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedMultipartS3(transfer,MultipartPlanTest.NOW),field);
        }
    }

    @Test void candidate_multipart_preserves_purpose_locator_and_composite_origin(){
        var transfer=verified(ResultTransfer.Purpose.CANDIDATE);
        var output=RenderOutput.verifiedCandidateMultipartS3(transfer,MultipartPlanTest.NOW);
        assertEquals(transfer.getId(),output.getResultTransferId());
        assertEquals(transfer.getTaskId(),output.getTaskId().longValue());
        assertEquals(transfer.getAttemptId(),output.getAttemptId().longValue());
        assertEquals(transfer.recordedLocator().orElseThrow(),output.locator());
        assertEquals(transfer.getWorkerWholeSha256(),output.getSha256());
        assertEquals(ResultTransfer.VerificationProof.STORAGE_CHECKSUM,transfer.getVerificationProof());
        assertEquals(ResultTransfer.VerificationProof.TRUSTED_WORKER_MULTIPART,output.getVerificationProof());
        assertEquals("COMPOSITE",output.getStorageChecksumType());
        assertNotEquals(MultipartEvidence.base64(output.getSha256()),output.getStorageChecksumValue());
        assertTrue(output.sameS3Identity(RenderOutput.verifiedCandidateMultipartS3(transfer,MultipartPlanTest.NOW.plusSeconds(1))));
        assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedMultipartS3(transfer,MultipartPlanTest.NOW));
        assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedCandidateMultipartS3(verified(),MultipartPlanTest.NOW));
        assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedS3(transfer,MultipartPlanTest.NOW));
    }

    @Test void candidate_rejects_changed_evidence_without_mutating_the_transfer(){
        var badValues=new LinkedHashMap<String,Object>();
        badValues.put("purpose",ResultTransfer.Purpose.NORMAL);
        badValues.put("state",ResultTransfer.State.HELD);
        badValues.put("uploadMode",ResultTransfer.UploadMode.PUT);
        badValues.put("multipartOperation",ResultTransfer.MultipartOperation.COMPLETING);
        badValues.put("executionRound",2);badValues.put("inputFingerprint","f".repeat(64));
        badValues.put("fileFormat","PNG");badValues.put("expectedSize",1L);
        badValues.put("workerWholeSha256","f".repeat(64));badValues.put("versionId","other-version");
        badValues.put("multipartUploadId","other-upload");badValues.put("storageTargetFingerprint",null);
        badValues.put("uploadAuthorizedUntil",null);
        badValues.put("storageChecksumValue",MultipartEvidence.base64("b".repeat(64)));
        badValues.put("storageChecksumType","FULL_OBJECT");badValues.put("storageChecksumAlgorithm","SHA1");
        badValues.put("verificationProof",ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT);
        badValues.put("bucket","");badValues.put("objectKey","");
        for(var entry:badValues.entrySet()){
            var transfer=verified(ResultTransfer.Purpose.CANDIDATE);
            ReflectionTestUtils.setField(transfer,entry.getKey(),entry.getValue());
            String plan=transfer.getMultipartPlan(),manifest=transfer.getMultipartCompletionManifest(),receipt=transfer.getMultipartReceipt();
            var state=transfer.getState();var updatedAt=transfer.getUpdatedAt();
            assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedCandidateMultipartS3(transfer,MultipartPlanTest.NOW),entry.getKey());
            assertEquals(plan,transfer.getMultipartPlan());assertEquals(manifest,transfer.getMultipartCompletionManifest());
            assertEquals(receipt,transfer.getMultipartReceipt());assertEquals(state,transfer.getState());assertEquals(updatedAt,transfer.getUpdatedAt());
        }
    }

    @Test void candidate_missing_unknown_or_incomplete_evidence_cannot_be_promoted(){
        for(String field:List.of("multipartPlan","multipartCompletionManifest","multipartReceipt")){
            for(String bad:List.of("{}","null","UNKNOWN")){
                var transfer=verified(ResultTransfer.Purpose.CANDIDATE);ReflectionTestUtils.setField(transfer,field,bad);
                assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedCandidateMultipartS3(transfer,MultipartPlanTest.NOW),field+":"+bad);
                assertEquals(bad,ReflectionTestUtils.getField(transfer,field));assertEquals(ResultTransfer.State.VERIFIED,transfer.getState());
            }
            var transfer=verified(ResultTransfer.Purpose.CANDIDATE);ReflectionTestUtils.setField(transfer,field,null);
            assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedCandidateMultipartS3(transfer,MultipartPlanTest.NOW),field);
        }
        for(String bad:List.of("","null")){
            var transfer=verified(ResultTransfer.Purpose.CANDIDATE);ReflectionTestUtils.setField(transfer,"versionId",bad);
            assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedCandidateMultipartS3(transfer,MultipartPlanTest.NOW));
        }
    }

    @Test void candidate_receipt_and_manifest_bind_every_completed_part(){
        var json=JsonMapper.builder().build();
        for(String field:List.of("operation","uploadId","versionId","checksumType","checksum","listParts","partNumber","size","etag","checksumSHA256")){
            var transfer=verified(ResultTransfer.Purpose.CANDIDATE);
            var receipt=(ObjectNode)json.readTree(transfer.getMultipartReceipt());
            if(field.equals("listParts"))receipt.putArray("listParts");
            else if(List.of("partNumber","size","etag","checksumSHA256").contains(field)){
                var part=(ObjectNode)receipt.path("listParts").get(0);
                if(field.equals("partNumber")||field.equals("size"))part.put(field,9);
                else part.put(field,"different");
            }else receipt.put(field,"different");
            ReflectionTestUtils.setField(transfer,"multipartReceipt",json.writeValueAsString(receipt));
            assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedCandidateMultipartS3(transfer,MultipartPlanTest.NOW),field);
        }
        var transfer=verified(ResultTransfer.Purpose.CANDIDATE);
        ReflectionTestUtils.setField(transfer,"multipartCompletionManifest",transfer.getMultipartCompletionManifest().replace("one","different"));
        assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedCandidateMultipartS3(transfer,MultipartPlanTest.NOW));
    }
}
