package io.rendergrid.server.domain.task.dto;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import com.fasterxml.jackson.annotation.JsonCreator;
import tools.jackson.databind.JsonNode;

public record ExecutionReportRequest(Long durationMillis, Integer exitCode, String failureReason, String errorMessage) {
    public ExecutionReportRequest {
        if (durationMillis == null || durationMillis < 0
                || (failureReason != null && (failureReason.isBlank() || failureReason.length() > 255))
                || (errorMessage != null && errorMessage.length() > 16384)
                || (failureReason == null && (exitCode == null || exitCode != 0 || errorMessage != null))) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ExecutionReportRequest fromJson(JsonNode input) {
        JsonNode duration = input.get("durationMillis");
        JsonNode exit = input.get("exitCode");
        JsonNode reason = input.get("failureReason");
        JsonNode message = input.get("errorMessage");
        if (!input.isObject() || duration == null || !duration.isIntegralNumber() || !duration.canConvertToLong()
                || (exit != null && !exit.isNull() && (!exit.isIntegralNumber() || !exit.canConvertToInt()))
                || (reason != null && !reason.isNull() && !reason.isString())
                || (message != null && !message.isNull() && !message.isString())) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return new ExecutionReportRequest(duration.longValue(), exit == null || exit.isNull() ? null : exit.intValue(),
                reason == null || reason.isNull() ? null : reason.stringValue(), message == null || message.isNull() ? null : message.stringValue());
    }
}
