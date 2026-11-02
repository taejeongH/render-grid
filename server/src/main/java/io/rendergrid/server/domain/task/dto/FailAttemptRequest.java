package io.rendergrid.server.domain.task.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;

public record FailAttemptRequest(String failureReason, String errorMessage) {
    public FailAttemptRequest {
        if (failureReason == null || failureReason.isBlank() || failureReason.length() > 255
                || (errorMessage != null && errorMessage.length() > 16384)) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static FailAttemptRequest fromJson(JsonNode input) {
        JsonNode reason = input.get("failureReason");
        JsonNode message = input.get("errorMessage");
        if (!input.isObject() || reason == null || !reason.isString()
                || (message != null && !message.isNull() && !message.isString())) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return new FailAttemptRequest(reason.stringValue(), message == null || message.isNull() ? null : message.stringValue());
    }
}
