package io.rendergrid.server.domain.worker.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

// 초기 단일 슬롯 정책과 활성 실행·가용 슬롯의 모순을 검사하고 전달 목록을 불변 복사한다.
public record HeartbeatRequest(Integer availableSlots, Double cpuUsagePercent, Long memoryAvailableBytes,
                               List<Long> activeAttemptIds) {
    public HeartbeatRequest {
        if (availableSlots == null || availableSlots < 0 || availableSlots > 1 || activeAttemptIds == null
                || activeAttemptIds.size() > 1 || activeAttemptIds.stream().anyMatch(id -> id == null || id < 1)
                || (availableSlots == 1 && !activeAttemptIds.isEmpty())
                || (cpuUsagePercent != null && (!Double.isFinite(cpuUsagePercent) || cpuUsagePercent < 0 || cpuUsagePercent > 100))
                || (memoryAvailableBytes != null && memoryAvailableBytes < 0)) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        activeAttemptIds = List.copyOf(activeAttemptIds);
    }

    /**
     * 단일 슬롯 보고의 JSON 타입과 정수 범위를 검사한 뒤 자원·활성 실행 조합을 검증한다.
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static HeartbeatRequest fromJson(JsonNode input) {
        JsonNode slots = input.get("availableSlots");
        JsonNode cpu = input.get("cpuUsagePercent");
        JsonNode memory = input.get("memoryAvailableBytes");
        JsonNode ids = input.get("activeAttemptIds");
        if (!input.isObject() || slots == null || !slots.isIntegralNumber() || !slots.canConvertToInt()
                || (cpu != null && !cpu.isNull() && !cpu.isNumber())
                || (memory != null && !memory.isNull() && (!memory.isIntegralNumber() || !memory.canConvertToLong()))
                || ids == null || !ids.isArray() || ids.size() > 1) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        List<Long> attemptIds = new ArrayList<>();
        for (JsonNode id : ids) {
            if (!id.isIntegralNumber() || !id.canConvertToLong()) { throw new BusinessException(CommonErrorCode.INVALID_REQUEST); }
            attemptIds.add(id.longValue());
        }
        return new HeartbeatRequest(slots.intValue(), cpu == null || cpu.isNull() ? null : cpu.doubleValue(),
                memory == null || memory.isNull() ? null : memory.longValue(), attemptIds);
    }
}
