package io.rendergrid.server.domain.task.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public record ReceiveTaskRequest(UUID requestId) {
    public ReceiveTaskRequest {
        if (requestId == null) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
    }

    /** 문자열 UUID만 받아 축약 형식이나 숫자 입력이 요청 세대로 사용되지 않게 한다. */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ReceiveTaskRequest fromJson(JsonNode input) {
        JsonNode value = input.get("requestId");
        if (!input.isObject() || value == null || !value.isString()) throw invalid();
        return new ReceiveTaskRequest(parseId(value.stringValue()));
    }

    public static UUID parseId(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) throw invalid();
            return id;
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static BusinessException invalid() { return new BusinessException(CommonErrorCode.INVALID_REQUEST); }
}
