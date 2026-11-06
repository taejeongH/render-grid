package io.rendergrid.server.domain.output.dto;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;

public record ResultCandidateRequest(String inputFingerprint, int executionRound, String fileFormat,
                                     long fileSize, String sha256) {
    public ResultCandidateRequest {
        if (inputFingerprint == null || !inputFingerprint.matches("[a-f0-9]{64}") || executionRound < 1
                || !("PNG".equals(fileFormat) || "EXR".equals(fileFormat)) || fileSize < 1
                || sha256 == null || !sha256.matches("[a-f0-9]{64}")) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }
}
