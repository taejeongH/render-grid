package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutResponse;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.service.ResultTransferPutService;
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
@RequestMapping("/api/v1/internal/attempts/{attemptId}/result-transfers")
public class ResultTransferPutController {
    private final ResultTransferPutService resultTransferPutService;
    public ResultTransferPutController(ResultTransferPutService resultTransferPutService) { this.resultTransferPutService = resultTransferPutService; }

    @PostMapping public ResponseEntity<ResultTransferPutResponse> create(@PathVariable long attemptId,
            @RequestHeader(value = "X-Worker-Id", required = false) String workerId,
            @RequestHeader(value = "X-Recovery-Secret", required = false) String secret,
            @RequestBody ResultTransferPutRequest request) {
        return issue(attemptId, workerId, secret, request, null);
    }
    @PostMapping("/{transferId}/put-url") public ResponseEntity<ResultTransferPutResponse> reissue(@PathVariable long attemptId,
            @PathVariable UUID transferId, @RequestHeader(value = "X-Worker-Id", required = false) String workerId,
            @RequestHeader(value = "X-Recovery-Secret", required = false) String secret,
            @RequestBody ResultTransferPutRequest request) {
        return issue(attemptId, workerId, secret, request, transferId);
    }
    private ResponseEntity<ResultTransferPutResponse> issue(long attemptId, String workerId, String secret,
                                                           ResultTransferPutRequest request, UUID transferId) {
        if (attemptId < 1 || request == null || request.purpose() == ResultTransfer.Purpose.NORMAL && workerId == null)
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        Long parsedWorkerId = request.purpose() == ResultTransfer.Purpose.NORMAL ? WorkerIdParser.parse(workerId) : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(resultTransferPutService.issue(attemptId, parsedWorkerId, secret, request, transferId));
    }
}
