package io.rendergrid.server.domain.output.dto;

import io.rendergrid.server.domain.output.entity.ResultTransfer.State;
import java.util.UUID;

public record ResultTransferVerifyResponse(UUID transferId, State state, String versionId, String reason) {}
