package io.rendergrid.server.domain.output.model;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

/** whole-file SHA를 유도하지 않는다. 계획·서명된 파트·완료 COMPOSITE·정확 버전 HEAD의 연결만 검사한다. */
public final class MultipartEvidence {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private MultipartEvidence(){}
    public static String base64(String hex){return Base64.getEncoder().encodeToString(HexFormat.of().parseHex(hex));}
    public static String composite(MultipartTransferRequest plan) {
        try {
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            for(var part:plan.parts())digest.update(HexFormat.of().parseHex(part.sha256()));
            return Base64.getEncoder().encodeToString(digest.digest())+"-"+plan.parts().size();
        }catch(NoSuchAlgorithmException failure){throw new IllegalStateException("SHA-256을 사용할 수 없습니다.",failure);}
    }
    public static void requireManifest(MultipartTransferRequest plan,MultipartCompletionRequest manifest) {
        if(plan.parts().size()!=manifest.parts().size())throw conflict();
        for(int i=0;i<plan.parts().size();i++){
            var expected=plan.parts().get(i);var actual=manifest.parts().get(i);
            if(expected.partNumber()!=actual.partNumber() || expected.size()!=actual.size() || !expected.sha256().equals(actual.sha256()))throw conflict();
        }
    }
    public static void requireListed(MultipartTransferRequest plan,MultipartCompletionRequest manifest,ListPartsResponse listed) {
        requireManifest(plan,manifest);
        if(listed==null || Boolean.TRUE.equals(listed.isTruncated()) || listed.parts().size()!=plan.parts().size())throw conflict();
        for(int i=0;i<plan.parts().size();i++){
            var part=listed.parts().get(i);var expected=manifest.parts().get(i);
            if(!Integer.valueOf(expected.partNumber()).equals(part.partNumber()) || !Long.valueOf(expected.size()).equals(part.size())
                    || !expected.etag().equals(normalizeEtag(part.eTag()))
                    || part.checksumSHA256()!=null && !base64(expected.sha256()).equals(part.checksumSHA256()))throw conflict();
        }
        // ListParts의 checksum null만으로 통과 근거가 완성되지는 않는다. 아래 완료·HEAD가 추가로 필수다.
    }
    public static void requireCompleted(MultipartTransferRequest plan,CompleteMultipartUploadResponse response,HeadObjectResponse head) {
        String expected=composite(plan);String version=response==null?null:response.versionId();
        if(version==null || version.isBlank() || "null".equals(version) || !expected.equals(response.checksumSHA256())
                || !"COMPOSITE".equals(response.checksumTypeAsString()) || head==null
                || !version.equals(head.versionId()) || !Long.valueOf(plan.metadata().fileSize()).equals(head.contentLength())
                || !expected.equals(head.checksumSHA256()) || !"COMPOSITE".equals(head.checksumTypeAsString()))throw conflict();
    }
    public static String normalizeEtag(String value) {
        if(value==null)return null;String clean=value.strip();
        return clean.startsWith("\"") && clean.endsWith("\"") && clean.length()>1?clean.substring(1,clean.length()-1):clean;
    }
    /** 원격 재검증 없이 서버가 보존한 계획·manifest·완료 근거를 다시 연결한다. whole SHA는 Worker 주장이다. */
    public static void requireVerifiedNormalTransfer(ResultTransfer transfer){
        requireVerifiedTransfer(transfer, ResultTransfer.Purpose.NORMAL);
    }
    /** 후보 전용 진입점은 NORMAL 전송을 후보 권한으로 바꾸지 않는다. */
    public static void requireVerifiedCandidateTransfer(ResultTransfer transfer){
        requireVerifiedTransfer(transfer, ResultTransfer.Purpose.CANDIDATE);
    }
    private static void requireVerifiedTransfer(ResultTransfer transfer, ResultTransfer.Purpose purpose){
        try{
            if(transfer.getPurpose()!=purpose||transfer.getState()!=ResultTransfer.State.VERIFIED
                ||transfer.getUploadMode()!=ResultTransfer.UploadMode.MULTIPART||transfer.getMultipartOperation()!=ResultTransfer.MultipartOperation.COMPLETED
                ||transfer.getMultipartUploadId()==null||transfer.getMultipartUploadId().isBlank()||transfer.getStorageTargetFingerprint()==null||transfer.getUploadAuthorizedUntil()==null
                ||transfer.getVerificationProof()!=ResultTransfer.VerificationProof.STORAGE_CHECKSUM||!"SHA256".equals(transfer.getStorageChecksumAlgorithm())||!"COMPOSITE".equals(transfer.getStorageChecksumType()))throw invalidProof();
            var plan=JSON.readValue(transfer.getMultipartPlan(),MultipartTransferRequest.class);
            var manifest=JSON.readValue(transfer.getMultipartCompletionManifest(),MultipartCompletionRequest.class);requireManifest(plan,manifest);
            var metadata=plan.metadata();
            if(metadata.purpose()!=transfer.getPurpose()||metadata.executionRound()!=transfer.getExecutionRound()||!metadata.inputFingerprint().equals(transfer.getInputFingerprint())
                ||metadata.fileSize()!=transfer.getExpectedSize()||!metadata.fileFormat().equals(transfer.getFileFormat())||!metadata.sha256().equals(transfer.getWorkerWholeSha256())
                ||!composite(plan).equals(transfer.getStorageChecksumValue()))throw invalidProof();
            JsonNode receipt=JSON.readTree(transfer.getMultipartReceipt());
            if(!"COMPLETE".equals(receipt.path("operation").asString())||!Objects.equals(transfer.getMultipartUploadId(),receipt.path("uploadId").asString())
                ||!Objects.equals(transfer.getVersionId(),receipt.path("versionId").asString())||!"COMPOSITE".equals(receipt.path("checksumType").asString())
                ||!composite(plan).equals(receipt.path("checksum").asString())||!receipt.path("listParts").isArray()||receipt.path("listParts").size()!=manifest.parts().size())throw invalidProof();
            for(int i=0;i<manifest.parts().size();i++){
                var expected=manifest.parts().get(i);var actual=receipt.path("listParts").get(i);
                if(!actual.path("partNumber").isIntegralNumber()||actual.path("partNumber").intValue()!=expected.partNumber()
                    ||!actual.path("size").isIntegralNumber()||actual.path("size").longValue()!=expected.size()
                    ||!expected.etag().equals(normalizeEtag(actual.path("etag").asString()))||!actual.has("checksumSHA256")
                    ||!actual.get("checksumSHA256").isNull()&&!base64(expected.sha256()).equals(actual.get("checksumSHA256").asString()))throw invalidProof();
            }
            transfer.recordedLocator().orElseThrow(MultipartEvidence::invalidProof);
        }catch(IllegalArgumentException failure){throw failure;}catch(RuntimeException failure){throw new IllegalArgumentException("서버 Multipart 완료 근거가 유효하지 않습니다.",failure);}
    }
    private static IllegalArgumentException invalidProof(){return new IllegalArgumentException("서버 Multipart 완료 근거가 유효하지 않습니다.");}
    private static BusinessException conflict(){return new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);}
}
