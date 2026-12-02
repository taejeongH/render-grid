package io.rendergrid.server.output;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.entity.ResultTransfer.MultipartOperation;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import static org.junit.jupiter.api.Assertions.*;

class MultipartPlanTest {
    static final Instant NOW=Instant.parse("2026-12-02T00:00:00Z");
    static MultipartTransferRequest plan(){return new MultipartTransferRequest(new ResultTransferPutRequest(ResultTransfer.Purpose.NORMAL,"a".repeat(64),1,"EXR",6*1024*1024,"b".repeat(64)),
        List.of(new MultipartTransferRequest.Part(1,5*1024*1024,"c".repeat(64)),new MultipartTransferRequest.Part(2,1024*1024,"d".repeat(64))));}
    static MultipartCompletionRequest manifest(){return new MultipartCompletionRequest(List.of(new MultipartCompletionRequest.Part(1,5*1024*1024,"c".repeat(64),"\"one\""),new MultipartCompletionRequest.Part(2,1024*1024,"d".repeat(64),"two")));}
    static ResultTransfer transfer(){return new ResultTransfer(UUID.randomUUID(),1,2,1,"a".repeat(64),ResultTransfer.Purpose.NORMAL,"bucket","key",6*1024*1024,"EXR","b".repeat(64),NOW);}
    @Test void plan_enforces_aws_order_minimum_total_and_immutability(){
        assertThrows(BusinessException.class,()->new MultipartTransferRequest(plan().metadata(),List.of(new MultipartTransferRequest.Part(1,1,"c".repeat(64)),new MultipartTransferRequest.Part(2,6*1024*1024-1,"d".repeat(64)))));
        assertThrows(BusinessException.class,()->new MultipartTransferRequest(plan().metadata(),List.of(new MultipartTransferRequest.Part(2,6*1024*1024,"c".repeat(64)))));
        assertThrows(UnsupportedOperationException.class,()->plan().parts().clear());
        assertThrows(BusinessException.class,()->new MultipartCompletionRequest(List.of(new MultipartCompletionRequest.Part(1,1,"a".repeat(64),"bad\nvalue"))));
    }
    @Test void lifecycle_rejects_parallel_claim_and_held_resume(){
        var transfer=transfer();transfer.reserveMultipart("{}","e".repeat(64),NOW.plusSeconds(30),NOW);
        assertThrows(IllegalStateException.class,()->transfer.reserveMultipart("{}","e".repeat(64),NOW.plusSeconds(30),NOW));
        transfer.multipartCreated("owned-upload",NOW);transfer.reserveMultipartOperation(MultipartOperation.COMPLETING,"{}",NOW);
        assertThrows(IllegalStateException.class,()->transfer.reserveMultipartOperation(MultipartOperation.ABORTING,null,NOW));
        transfer.holdMultipart("unknown",NOW);assertThrows(IllegalStateException.class,()->transfer.multipartCreated("new",NOW));
        assertEquals("owned-upload",transfer.getMultipartUploadId());assertEquals("{}",transfer.getMultipartPlan());
    }
    @Test void composite_is_not_whole_sha_and_mp_final_output_stays_rejected(){
        String composite=MultipartEvidence.composite(plan());assertTrue(composite.endsWith("-2"));assertNotEquals(MultipartEvidence.base64("b".repeat(64)),composite);
        var transfer=transfer();transfer.reserveMultipart("{}","e".repeat(64),NOW.plusSeconds(30),NOW);transfer.multipartCreated("upload",NOW);
        transfer.reserveMultipartOperation(MultipartOperation.COMPLETING,"{}",NOW);transfer.completeMultipartEvidence("v1",composite,"receipt",NOW);
        assertEquals(ResultTransfer.State.VERIFIED,transfer.getState());assertFalse(transfer.hasPutAuthorization());
        assertThrows(IllegalArgumentException.class,()->RenderOutput.verifiedS3(transfer,NOW));
    }
    @Test void missing_list_checksum_needs_complete_and_exact_head_chain(){
        var list=ListPartsResponse.builder().parts(Part.builder().partNumber(1).size(5L*1024*1024).eTag("one").build(),Part.builder().partNumber(2).size(1024L*1024).eTag("two").build()).build();
        MultipartEvidence.requireListed(plan(),manifest(),list);
        String composite=MultipartEvidence.composite(plan());
        var response=CompleteMultipartUploadResponse.builder().versionId("v1").checksumSHA256(composite).checksumType("COMPOSITE").build();
        var head=HeadObjectResponse.builder().versionId("v1").contentLength(6L*1024*1024).checksumSHA256(composite).checksumType("COMPOSITE").build();
        MultipartEvidence.requireCompleted(plan(),response,head);
        assertThrows(BusinessException.class,()->MultipartEvidence.requireCompleted(plan(),response.toBuilder().versionId(null).build(),head));
        assertThrows(BusinessException.class,()->MultipartEvidence.requireCompleted(plan(),response,head.toBuilder().versionId("latest-other").build()));
        assertThrows(BusinessException.class,()->MultipartEvidence.requireCompleted(plan(),response,head.toBuilder().checksumType((String)null).build()));
    }
    @Test void wrong_part_checksum_etag_count_and_explicit_type_fail(){
        var list=ListPartsResponse.builder().parts(Part.builder().partNumber(1).size(5L*1024*1024).eTag("one").checksumSHA256("wrong").build(),Part.builder().partNumber(2).size(1024L*1024).eTag("two").build()).build();
        assertThrows(BusinessException.class,()->MultipartEvidence.requireListed(plan(),manifest(),list));
        assertThrows(BusinessException.class,()->MultipartEvidence.requireListed(plan(),manifest(),list.toBuilder().parts(List.of()).build()));
        assertThrows(BusinessException.class,()->MultipartEvidence.requireListed(plan(),manifest(),list.toBuilder().isTruncated(true).build()));
    }
    @Test void abort_is_conservative_held_with_evidence(){
        var transfer=transfer();transfer.reserveMultipart("{}","e".repeat(64),NOW.plusSeconds(30),NOW);transfer.multipartCreated("upload",NOW);
        transfer.reserveMultipartOperation(MultipartOperation.ABORTING,null,NOW);transfer.abortMultipartEvidence("aborted",NOW);
        assertEquals(ResultTransfer.State.HELD,transfer.getState());assertEquals(MultipartOperation.ABORTED,transfer.getMultipartOperation());
        assertEquals("upload",transfer.getMultipartUploadId());assertNull(transfer.getVersionId());
    }
}
