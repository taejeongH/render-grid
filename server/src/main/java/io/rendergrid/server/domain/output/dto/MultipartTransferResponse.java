package io.rendergrid.server.domain.output.dto;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record MultipartTransferResponse(UUID transferId,String state,String operation,String versionId,String checksumType,String checksumValue,List<PartUrl> parts) {
    public record PartUrl(int partNumber,long size,String sha256,URI uploadUrl,Map<String,List<String>> requiredHeaders,Instant expiresAt) {
        @Override public String toString(){return "PartUrl[partNumber="+partNumber+", URL 보호됨]";}
    }
    public MultipartTransferResponse {parts=List.copyOf(parts);}
    @Override public String toString(){return "MultipartTransferResponse[transferId="+transferId+", state="+state+", URL 보호됨]";}
}
