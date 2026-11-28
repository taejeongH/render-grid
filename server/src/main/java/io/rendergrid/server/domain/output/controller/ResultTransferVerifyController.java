package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.domain.output.dto.ResultTransferVerifyRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferVerifyResponse;
import io.rendergrid.server.domain.output.service.ResultTransferVerifyService;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ResultTransferVerifyController {
    private final ResultTransferVerifyService resultTransferVerifyService;
    public ResultTransferVerifyController(ResultTransferVerifyService resultTransferVerifyService) { this.resultTransferVerifyService = resultTransferVerifyService; }
    @PostMapping("/api/v1/internal/attempts/{attemptId}/result-transfers/{transferId}/verify")
    public ResponseEntity<ResultTransferVerifyResponse> verify(@PathVariable long attemptId, @PathVariable UUID transferId,
            @RequestHeader(value = "X-Worker-Id", required = false) String workerId,
            @RequestHeader(value = "X-Recovery-Secret", required = false) String secret,
            @RequestBody ResultTransferVerifyRequest request) {
        if (attemptId < 1 || request == null) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        Long parsed = workerId == null ? null : WorkerIdParser.parse(workerId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(resultTransferVerifyService.verify(attemptId, transferId, parsed, secret, request.versionId()));
    }
}
