package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.MultipartTransferResponse;
import io.rendergrid.server.domain.output.dto.MultipartStatusRequest;
import io.rendergrid.server.domain.output.dto.MultipartStatusResponse;
import io.rendergrid.server.domain.output.service.ResultTransferMultipartService;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/internal/attempts/{attemptId}/result-transfers/multipart")
public class ResultTransferMultipartController {
    private final ResultTransferMultipartService resultTransferMultipartService;
    public ResultTransferMultipartController(ResultTransferMultipartService resultTransferMultipartService){this.resultTransferMultipartService=resultTransferMultipartService;}
    @PostMapping("/{transferId}/status") public ResponseEntity<MultipartStatusResponse> status(@PathVariable long attemptId,@PathVariable UUID transferId,
            @RequestHeader(value="X-Worker-Id",required=false) String worker,@RequestBody MultipartStatusRequest request){
        requireAttempt(attemptId);return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(resultTransferMultipartService.status(attemptId,transferId,worker(worker),request));
    }
    @PostMapping public ResponseEntity<MultipartTransferResponse> create(@PathVariable long attemptId,
            @RequestHeader(value="X-Worker-Id",required=false) String worker,@RequestHeader(value="X-Recovery-Secret",required=false) String secret,
            @RequestBody MultipartTransferRequest request) {
        requireAttempt(attemptId);return response(resultTransferMultipartService.create(attemptId,worker(worker),secret,request));
    }
    @PostMapping("/{transferId}/part-urls") public ResponseEntity<MultipartTransferResponse> urls(@PathVariable long attemptId,@PathVariable UUID transferId,
            @RequestHeader(value="X-Worker-Id",required=false) String worker,@RequestHeader(value="X-Recovery-Secret",required=false) String secret,
            @RequestBody(required=false) Map<String,Object> body) {
        requireAttempt(attemptId);requireEmpty(body);return response(resultTransferMultipartService.urls(attemptId,transferId,worker(worker),secret));
    }
    @PostMapping("/{transferId}/complete") public ResponseEntity<MultipartTransferResponse> complete(@PathVariable long attemptId,@PathVariable UUID transferId,
            @RequestHeader(value="X-Worker-Id",required=false) String worker,@RequestHeader(value="X-Recovery-Secret",required=false) String secret,
            @RequestBody MultipartCompletionRequest request) {
        requireAttempt(attemptId);return response(resultTransferMultipartService.complete(attemptId,transferId,worker(worker),secret,request));
    }
    @PostMapping("/{transferId}/abort") public ResponseEntity<MultipartTransferResponse> abort(@PathVariable long attemptId,@PathVariable UUID transferId,
            @RequestHeader(value="X-Worker-Id",required=false) String worker,@RequestHeader(value="X-Recovery-Secret",required=false) String secret,
            @RequestBody(required=false) Map<String,Object> body) {
        requireAttempt(attemptId);requireEmpty(body);return response(resultTransferMultipartService.abort(attemptId,transferId,worker(worker),secret));
    }
    private Long worker(String value){return value==null?null:WorkerIdParser.parse(value);}
    private void requireAttempt(long id){if(id<1)throw new BusinessException(CommonErrorCode.INVALID_REQUEST);}
    private void requireEmpty(Map<String,Object> body){if(body!=null&&!body.isEmpty())throw new BusinessException(CommonErrorCode.INVALID_REQUEST);}
    private ResponseEntity<MultipartTransferResponse> response(MultipartTransferResponse result){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);}
}
