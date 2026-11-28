package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.domain.output.dto.CompleteOutputResponse;
import io.rendergrid.server.domain.output.service.ResultTransferFinalizeService;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ResultTransferFinalizeController {
    private final ResultTransferFinalizeService resultTransferFinalizeService;
    public ResultTransferFinalizeController(ResultTransferFinalizeService resultTransferFinalizeService) {
        this.resultTransferFinalizeService = resultTransferFinalizeService;
    }
    @PostMapping("/api/v1/internal/attempts/{attemptId}/result-transfers/{transferId}/finalize")
    public ResponseEntity<CompleteOutputResponse> finalizeNormal(@PathVariable long attemptId, @PathVariable UUID transferId,
            @RequestHeader("X-Worker-Id") String workerId, @RequestBody(required = false) Map<String, Object> body) {
        if (attemptId < 1 || body != null && !body.isEmpty()) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(resultTransferFinalizeService.finalizeNormal(attemptId, transferId, WorkerIdParser.parse(workerId)));
    }
    @PostMapping("/api/v1/internal/attempts/{attemptId}/result-transfers/{transferId}/adopt")
    public ResponseEntity<ResultCandidateService.Decision> finalizeCandidate(@PathVariable long attemptId, @PathVariable UUID transferId,
            @RequestHeader("X-Recovery-Secret") String secret, @RequestBody(required = false) Map<String, Object> body) {
        if (attemptId < 1 || body != null && !body.isEmpty()) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(resultTransferFinalizeService.finalizeCandidate(attemptId, transferId, secret));
    }
}
