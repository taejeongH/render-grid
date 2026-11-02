package io.rendergrid.server.domain.output.dto;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;

public record CompleteOutputRequest(String fileFormat) {
    public CompleteOutputRequest {
        if (!"PNG".equals(fileFormat) && !"EXR".equals(fileFormat)) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }
}
