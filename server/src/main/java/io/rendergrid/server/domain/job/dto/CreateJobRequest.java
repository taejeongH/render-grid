package io.rendergrid.server.domain.job.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;

// 필수 값·Scene·프레임 범위의 업무 검증은 JobService가 실제 분석 결과와 함께 수행한다.
public record CreateJobRequest(Long projectId, String blendFile, String sceneName, Integer startFrame, Integer endFrame) {
    /**
     * JSON의 정수·문자열 타입과 정수 표현 범위를 검사해 암묵적 변환 없이 Job 생성 입력을 만든다.
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static CreateJobRequest fromJson(JsonNode input) {
        // 숫자 문자열이나 소수를 정수로 자동 변환하면 사용자가 요청한 프레임이 바뀔 수 있다.
        if (!input.isObject() || !isInteger(input.get("projectId")) || !input.get("projectId").canConvertToLong()
                || !isInteger(input.get("startFrame")) || !input.get("startFrame").canConvertToInt()
                || !isInteger(input.get("endFrame")) || !input.get("endFrame").canConvertToInt()
                || input.get("blendFile") == null || !input.get("blendFile").isString()
                || input.get("sceneName") == null || !input.get("sceneName").isString()) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return new CreateJobRequest(input.get("projectId").longValue(), input.get("blendFile").stringValue(),
                input.get("sceneName").stringValue(), input.get("startFrame").intValue(), input.get("endFrame").intValue());
    }

    private static boolean isInteger(JsonNode value) { return value != null && value.isIntegralNumber(); }
}
