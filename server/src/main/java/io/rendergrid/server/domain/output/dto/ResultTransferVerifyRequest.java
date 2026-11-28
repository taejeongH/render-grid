package io.rendergrid.server.domain.output.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;

public record ResultTransferVerifyRequest(String versionId) {
    public ResultTransferVerifyRequest {
        if (versionId == null || versionId.isBlank() || "null".equals(versionId))
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
    }
    @JsonAnySetter public void rejectUnknown(String name, Object value) {
        throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
    }
}
