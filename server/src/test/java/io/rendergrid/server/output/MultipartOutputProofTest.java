package io.rendergrid.server.output;

import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 영속 근거를 독립 교체한 부정 fixture다. 실제 저장소나 권한 검사 대역을 성공으로 해석하지 않는다. */
class MultipartOutputProofTest {
    static ResultTransfer verified(){
        var json=JsonMapper.builder().build();var plan=MultipartPlanTest.plan();var manifest=MultipartPlanTest.manifest();var transfer=MultipartPlanTest.transfer();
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
}
