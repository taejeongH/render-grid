package io.rendergrid.server.domain.output.dto;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record ResultTransferPutResponse(UUID transferId, String mode, URI uploadUrl,
                                        Map<String, List<String>> requiredHeaders, Instant expiresAt) {
    @Override public String toString() { return "ResultTransferPutResponse[transferId=" + transferId + ", URL 생략]"; }
}
