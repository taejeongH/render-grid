package io.rendergrid.server.domain.task.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import tools.jackson.databind.JsonNode;

public record ReceiveConfirmationRequest(String inputFingerprint, int executionRound) {
    public ReceiveConfirmationRequest {
        if (inputFingerprint == null || !inputFingerprint.matches("[0-9a-f]{64}") || executionRound < 1) throw invalid();
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ReceiveConfirmationRequest fromJson(JsonNode input) {
        if (input == null || !input.isObject()) throw invalid();
        JsonNode fingerprint = input.get("inputFingerprint"), round = input.get("executionRound");
        if (!input.isObject() || fingerprint == null || !fingerprint.isString() || round == null
                || !round.isIntegralNumber() || !round.canConvertToInt()) throw invalid();
        return new ReceiveConfirmationRequest(fingerprint.stringValue(), round.intValue());
    }

    private static BusinessException invalid() { return new BusinessException(CommonErrorCode.INVALID_REQUEST); }
}
