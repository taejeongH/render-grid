package io.rendergrid.server.domain.task.dto;

import java.time.Instant;

public record ClaimTaskResponse(long taskId, long attemptId, Instant leaseExpiresAt, long projectId,
                                String blendFile, String sceneName, int frameNumber, String renderEngine, String device,
                                String recoverySecret, String inputFingerprint, int executionRound) {
    public ClaimTaskResponse(long taskId, long attemptId, Instant leaseExpiresAt, long projectId,
                             String blendFile, String sceneName, int frameNumber, String renderEngine, String device) {
        this(taskId, attemptId, leaseExpiresAt, projectId, blendFile, sceneName, frameNumber, renderEngine, device, null, null, 1);
    }
    @Override public String toString() { return "ClaimTaskResponse[attemptId=" + attemptId + ", 인증 정보 보호됨]"; }
}
