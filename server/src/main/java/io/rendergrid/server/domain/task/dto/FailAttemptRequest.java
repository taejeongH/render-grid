package io.rendergrid.server.domain.task.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;

// 실패 원인은 필수로 받고 진단 길이를 제한한다. 재시도 가능 여부는 서비스가 판정한다.
public record FailAttemptRequest(String failureReason, String errorMessage, MemoryUsage memoryUsage) {
    public FailAttemptRequest(String failureReason, String errorMessage) {
        this(failureReason, errorMessage, null);
    }
    public FailAttemptRequest {
        MemoryUsage.validateFailure(failureReason, memoryUsage);
        if (failureReason == null || failureReason.isBlank() || failureReason.length() > 255
                || (errorMessage != null && errorMessage.length() > 16384)) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }

    /**
     * 실패 원인과 선택적 상세 메시지의 JSON 타입을 엄격하게 검사한다.
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static FailAttemptRequest fromJson(JsonNode input) {
        JsonNode reason = input.get("failureReason");
        JsonNode message = input.get("errorMessage");
        if (!input.isObject() || reason == null || !reason.isString()
                || (message != null && !message.isNull() && !message.isString())) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return new FailAttemptRequest(reason.stringValue(), message == null || message.isNull() ? null : message.stringValue(), MemoryUsage.fromJson(input.get("memoryUsage")));
    }
}
