package io.rendergrid.server.domain.output.model;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

/** whole-file SHA를 유도하지 않는다. 계획·서명된 파트·완료 COMPOSITE·정확 버전 HEAD의 연결만 검사한다. */
public final class MultipartEvidence {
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
    private static BusinessException conflict(){return new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);}
}
