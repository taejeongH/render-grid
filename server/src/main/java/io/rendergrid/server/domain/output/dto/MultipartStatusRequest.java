package io.rendergrid.server.domain.output.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;

/** URL 질의 문자열 대신 본문으로 기존 진행권의 불변 결합을 확인한다. */
public record MultipartStatusRequest(String uploadId,String workerUploadTargetFingerprint,MultipartTransferRequest plan,MultipartCompletionRequest manifest) {
    public MultipartStatusRequest {
        if(uploadId==null||uploadId.isBlank()||workerUploadTargetFingerprint==null||!workerUploadTargetFingerprint.matches("[0-9a-f]{64}")||plan==null||manifest==null)
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
    }
    @JsonAnySetter public void rejectUnknown(String name,Object value){throw new BusinessException(CommonErrorCode.INVALID_REQUEST);}
}
