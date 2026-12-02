package io.rendergrid.server.domain.output.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import java.util.List;
import java.util.Objects;

public record MultipartCompletionRequest(List<Part> parts) {
    public record Part(int partNumber,long size,String sha256,String etag) {
        public Part {
            new MultipartTransferRequest.Part(partNumber,size,sha256);
            if(etag==null || etag.isBlank() || etag.chars().anyMatch(Character::isISOControl))throw invalid();
            etag=etag.strip();
            if(etag.startsWith("\"") && etag.endsWith("\"") && etag.length()>1)etag=etag.substring(1,etag.length()-1);
            if(etag.isBlank())throw invalid();
        }
        @JsonAnySetter public void rejectUnknown(String name,Object value){throw invalid();}
    }
    public MultipartCompletionRequest {
        if(parts==null || parts.isEmpty() || parts.size()>10000 || parts.stream().anyMatch(Objects::isNull))throw invalid();
        parts=List.copyOf(parts);
        for(int i=0;i<parts.size();i++)if(parts.get(i).partNumber()!=i+1)throw invalid();
    }
    @JsonAnySetter public void rejectUnknown(String name,Object value){throw invalid();}
    private static BusinessException invalid(){return new BusinessException(CommonErrorCode.INVALID_REQUEST);}
}
