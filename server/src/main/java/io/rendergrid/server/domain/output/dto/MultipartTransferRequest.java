package io.rendergrid.server.domain.output.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import java.util.List;
import java.util.Objects;

/** 파트 순서·경계·해시는 처음 허가한 뒤 바꾸지 않는다. */
public record MultipartTransferRequest(ResultTransferPutRequest metadata,List<Part> parts) {
    public record Part(int partNumber,long size,String sha256) {
        public Part {
            if(partNumber<1 || partNumber>10000 || size<1 || size>5L*1024*1024*1024
                    || sha256==null || !sha256.matches("[a-f0-9]{64}"))throw invalid();
        }
        @JsonAnySetter public void rejectUnknown(String name,Object value){throw invalid();}
    }
    public MultipartTransferRequest {
        if(metadata==null || parts==null || parts.isEmpty() || parts.size()>10000 || parts.stream().anyMatch(Objects::isNull))throw invalid();
        parts=List.copyOf(parts);long total=0;
        for(int i=0;i<parts.size();i++) {
            Part part=parts.get(i);
            if(part.partNumber()!=i+1 || i<parts.size()-1 && part.size()<5L*1024*1024)throw invalid();
            try{total=Math.addExact(total,part.size());}catch(ArithmeticException overflow){throw invalid();}
        }
        if(total!=metadata.fileSize())throw invalid();
    }
    @JsonAnySetter public void rejectUnknown(String name,Object value){throw invalid();}
    private static BusinessException invalid(){return new BusinessException(CommonErrorCode.INVALID_REQUEST);}
}
