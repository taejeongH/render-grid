package io.rendergrid.server.domain.task.dto;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import com.fasterxml.jackson.annotation.JsonCreator;
import tools.jackson.databind.JsonNode;

// 성공 보고는 종료 코드 0과 오류 없음의 조합만 허용하고 실패 진단 길이를 제한한다.
public record ExecutionReportRequest(Long durationMillis, Integer exitCode, String failureReason, String errorMessage, MemoryUsage memoryUsage) {
    public ExecutionReportRequest(Long durationMillis, Integer exitCode, String failureReason, String errorMessage) {
        this(durationMillis, exitCode, failureReason, errorMessage, null);
    }
    public ExecutionReportRequest {
        MemoryUsage.validateFailure(failureReason, memoryUsage);
        if (durationMillis == null || durationMillis < 0
                || (failureReason != null && (failureReason.isBlank() || failureReason.length() > 255))
                || (errorMessage != null && errorMessage.length() > 16384)
                || (failureReason == null && (exitCode == null || exitCode != 0 || errorMessage != null))) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }

    /**
     * 실행 관측 필드의 JSON 타입과 표현 범위를 검사하며 성공·실패 조합 검증은 생성자에서 수행한다.
     */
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
                reason == null || reason.isNull() ? null : reason.stringValue(), message == null || message.isNull() ? null : message.stringValue(), MemoryUsage.fromJson(input.get("memoryUsage")));
    }
}
