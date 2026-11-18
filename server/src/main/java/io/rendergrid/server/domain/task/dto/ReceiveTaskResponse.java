package io.rendergrid.server.domain.task.dto;

import java.time.Instant;

/** 수신 연결로 전달할 실행 입력이며 복구 비밀값은 포함하지 않는다. */
public record ReceiveTaskResponse(long taskId, long attemptId, Instant leaseExpiresAt, long projectId,
                                  String blendFile, String sceneName, int frameNumber, String renderEngine,
                                  String device, String inputFingerprint, int executionRound) {
    public static ReceiveTaskResponse from(ClaimTaskResponse response) {
        return new ReceiveTaskResponse(response.taskId(), response.attemptId(), response.leaseExpiresAt(),
                response.projectId(), response.blendFile(), response.sceneName(), response.frameNumber(),
                response.renderEngine(), response.device(), response.inputFingerprint(), response.executionRound());
    }
}
