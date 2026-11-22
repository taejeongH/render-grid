package io.rendergrid.server.domain.worker.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;

// Worker 이름과 보고된 자원의 범위를 검증하되 미수집 자원은 null로 허용한다.
public record RegisterWorkerRequest(String name, Integer cpuCores, Long memoryBytes, Long renderMemoryLimitBytes) {
    public RegisterWorkerRequest(String name, Integer cpuCores, Long memoryBytes) {
        this(name, cpuCores, memoryBytes, null);
    }
    public RegisterWorkerRequest {
        if (name == null || name.isBlank() || name.length() > 255 || name.chars().anyMatch(Character::isISOControl)
                || (cpuCores != null && cpuCores < 1) || (memoryBytes != null && memoryBytes < 1)
                || (renderMemoryLimitBytes != null && (renderMemoryLimitBytes < 1 || renderMemoryLimitBytes == Long.MAX_VALUE))) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }

    /**
     * Worker 이름과 선택적 자원 값의 JSON 타입을 확인해 등록 입력을 만든다.
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static RegisterWorkerRequest fromJson(JsonNode input) {
        if (!input.isObject() || input.get("name") == null || !input.get("name").isString()
                || !optionalInteger(input.get("cpuCores"), true) || !optionalInteger(input.get("memoryBytes"), false)
                || !optionalInteger(input.get("renderMemoryLimitBytes"), false)) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return new RegisterWorkerRequest(input.get("name").stringValue(),
                input.get("cpuCores") == null || input.get("cpuCores").isNull() ? null : input.get("cpuCores").intValue(),
                input.get("memoryBytes") == null || input.get("memoryBytes").isNull() ? null : input.get("memoryBytes").longValue(),
                input.get("renderMemoryLimitBytes") == null || input.get("renderMemoryLimitBytes").isNull() ? null : input.get("renderMemoryLimitBytes").longValue());
    }

    /**
     * 미수집 자원은 허용하되 값이 있으면 요청 필드의 정수 타입과 표현 범위를 검사한다.
     */
    private static boolean optionalInteger(JsonNode value, boolean intValue) {
        return value == null || value.isNull() || (value.isIntegralNumber() && (intValue ? value.canConvertToInt() : value.canConvertToLong()));
    }
}
