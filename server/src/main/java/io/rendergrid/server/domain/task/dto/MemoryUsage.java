package io.rendergrid.server.domain.task.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;
import io.rendergrid.server.domain.task.entity.TaskAttempt;

/** Worker가 보고한 격리 그룹의 커널 관측값이다. 실제 필요 메모리의 추정치로 해석하지 않는다. */
public record MemoryUsage(long limitBytes, long peakBytes, long oomCount, long oomKillCount) {
    public MemoryUsage {
        if (limitBytes < 1 || limitBytes == Long.MAX_VALUE || peakBytes < 0 || oomCount < 0 || oomKillCount < 0) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }

    public static MemoryUsage from(TaskAttempt attempt) {
        return attempt.getMemoryLimitBytes() == null ? null : new MemoryUsage(attempt.getMemoryLimitBytes(),
                attempt.getMemoryPeakBytes(), attempt.getMemoryOomCount(), attempt.getMemoryOomKillCount());
    }

    public void recordOn(TaskAttempt attempt) {
        attempt.recordMemoryUsage(limitBytes, peakBytes, oomCount, oomKillCount);
    }

    public boolean limitExceeded() { return oomCount > 0 && oomKillCount > 0; }

    /** 누락은 이전 Worker와의 호환을 위해 허용하고 제공된 증거의 정수 타입은 엄격히 검사한다. */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static MemoryUsage fromJson(JsonNode input) {
        if (input == null || input.isNull()) return null;
        for (String field : new String[]{"limitBytes", "peakBytes", "oomCount", "oomKillCount"}) {
            JsonNode value = input.get(field);
            if (!input.isObject() || value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
                throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
            }
        }
        return new MemoryUsage(input.get("limitBytes").longValue(), input.get("peakBytes").longValue(),
                input.get("oomCount").longValue(), input.get("oomKillCount").longValue());
    }

    /** 메모리 부족 전이는 해당 실행의 로컬 OOM 증거가 있을 때만 허용한다. */
    public static void validateFailure(String reason, MemoryUsage usage) {
        if ("MEMORY_LIMIT_EXCEEDED".equals(reason) && (usage == null || !usage.limitExceeded())) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
    }
}
