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

    /**
     * 숫자 문자열이나 소수를 Worker ID로 보정하지 않고 정수 타입과 표현 범위를 검사한다.
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ClaimTaskRequest fromJson(JsonNode input) {
        JsonNode workerId = input.get("workerId");
        if (!input.isObject() || workerId == null || !workerId.isIntegralNumber() || !workerId.canConvertToLong()) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return new ClaimTaskRequest(workerId.longValue());
    }
}
