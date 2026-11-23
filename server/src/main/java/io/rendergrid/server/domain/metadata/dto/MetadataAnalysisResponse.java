package io.rendergrid.server.domain.metadata.dto;

import java.time.Instant;

/** 상태와 마지막 성공 결과는 별개다. 재분석 중이거나 실패해도 이전 결과는 제공한다. */
public record MetadataAnalysisResponse(long id, String status, int attempts, String errorCode,
        String errorMessage, boolean recoveryRequired, SceneMetadataResponse result,
        String resultVersion, Instant requestedAt, Instant completedAt) {}
