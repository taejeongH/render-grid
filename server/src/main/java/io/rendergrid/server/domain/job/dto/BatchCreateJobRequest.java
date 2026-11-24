package io.rendergrid.server.domain.job.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** 하나의 파일에서 선택한 Scene과 각 프레임 범위를 받는다. 묶음은 별도 영속 엔티티가 아니다. */
public record BatchCreateJobRequest(Long projectId, String blendFile, List<SceneRequest> scenes) {
    public record SceneRequest(String sceneName, Integer startFrame, Integer endFrame, String outputPrefix) {
        public SceneRequest(String sceneName, Integer startFrame, Integer endFrame) { this(sceneName, startFrame, endFrame, null); }
    }

    /** 단일 생성과 같이 숫자 문자열·소수의 암묵적 변환을 허용하지 않는다. */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static BatchCreateJobRequest fromJson(JsonNode input) {
        if (!input.isObject() || !isInteger(input.get("projectId")) || !input.get("projectId").canConvertToLong()
                || input.get("blendFile") == null || !input.get("blendFile").isString()
                || input.get("scenes") == null || !input.get("scenes").isArray()) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        List<SceneRequest> scenes = new ArrayList<>();
        for (JsonNode scene : input.get("scenes")) {
            if (!scene.isObject() || scene.get("sceneName") == null || !scene.get("sceneName").isString()
                    || !isInteger(scene.get("startFrame")) || !scene.get("startFrame").canConvertToInt()
                    || !isInteger(scene.get("endFrame")) || !scene.get("endFrame").canConvertToInt()) {
                throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
            }
            scenes.add(new SceneRequest(scene.get("sceneName").stringValue(), scene.get("startFrame").intValue(), scene.get("endFrame").intValue(), CreateJobRequest.readOutputPrefix(scene)));
        }
        return new BatchCreateJobRequest(input.get("projectId").longValue(), input.get("blendFile").stringValue(), List.copyOf(scenes));
    }

    private static boolean isInteger(JsonNode value) { return value != null && value.isIntegralNumber(); }
}
