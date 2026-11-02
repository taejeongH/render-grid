package io.rendergrid.server.domain.worker.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;

public record RegisterWorkerRequest(String name, Integer cpuCores, Long memoryBytes) {
    public RegisterWorkerRequest {
        if (name == null || name.isBlank() || name.length() > 255 || name.chars().anyMatch(Character::isISOControl)
                || (cpuCores != null && cpuCores < 1) || (memoryBytes != null && memoryBytes < 1)) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static RegisterWorkerRequest fromJson(JsonNode input) {
        if (!input.isObject() || input.get("name") == null || !input.get("name").isString()
                || !optionalInteger(input.get("cpuCores"), true) || !optionalInteger(input.get("memoryBytes"), false)) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return new RegisterWorkerRequest(input.get("name").stringValue(),
                input.get("cpuCores") == null || input.get("cpuCores").isNull() ? null : input.get("cpuCores").intValue(),
                input.get("memoryBytes") == null || input.get("memoryBytes").isNull() ? null : input.get("memoryBytes").longValue());
    }

    private static boolean optionalInteger(JsonNode value, boolean intValue) {
        return value == null || value.isNull() || (value.isIntegralNumber() && (intValue ? value.canConvertToInt() : value.canConvertToLong()));
    }
}
