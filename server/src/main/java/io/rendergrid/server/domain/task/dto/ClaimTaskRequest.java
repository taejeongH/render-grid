package io.rendergrid.server.domain.task.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;

public record ClaimTaskRequest(Long workerId) {
    public ClaimTaskRequest {
        if (workerId == null || workerId < 1) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ClaimTaskRequest fromJson(JsonNode input) {
        JsonNode workerId = input.get("workerId");
        if (!input.isObject() || workerId == null || !workerId.isIntegralNumber() || !workerId.canConvertToLong()) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return new ClaimTaskRequest(workerId.longValue());
    }
}
