package io.rendergrid.server.domain.output.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.output.entity.ResultTransfer.Purpose;

public record ResultTransferPutRequest(Purpose purpose, String inputFingerprint, int executionRound,
                                       String fileFormat, long fileSize, String sha256) {
    public ResultTransferPutRequest {
        if (purpose == null) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        new ResultCandidateRequest(inputFingerprint, executionRound, fileFormat, fileSize, sha256);
    }
    public ResultCandidateRequest metadata() {
        return new ResultCandidateRequest(inputFingerprint, executionRound, fileFormat, fileSize, sha256);
    }
    @JsonAnySetter public void rejectUnknown(String name, Object value) {
        throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
    }
}
