package io.rendergrid.server.domain.task.dto;

import java.time.Instant;

public record ClaimTaskResponse(long taskId, long attemptId, Instant leaseExpiresAt, long projectId,
                                String blendFile, String sceneName, int frameNumber, String renderEngine, String device) {}
