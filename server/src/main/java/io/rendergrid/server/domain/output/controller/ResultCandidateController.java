package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/internal/attempts/{attemptId}/candidate")
public class ResultCandidateController {
    private final ResultCandidateService resultCandidateService;
    public ResultCandidateController(ResultCandidateService resultCandidateService) { this.resultCandidateService = resultCandidateService; }

    @PostMapping("/check")
    public ResultCandidateService.Decision check(@PathVariable long attemptId, @RequestHeader("X-Recovery-Secret") String secret,
            @RequestBody ResultCandidateRequest request) {
        validate(attemptId);
        return resultCandidateService.check(attemptId, secret, request);
    }

    @PutMapping(value = "/output", consumes = "application/octet-stream")
    public ResponseEntity<Void> upload(@PathVariable long attemptId, @RequestHeader("X-Recovery-Secret") String secret,
            @RequestHeader("X-Input-Fingerprint") String fingerprint, @RequestHeader("X-Execution-Round") int round,
            @RequestHeader("X-Output-Format") String format, @RequestHeader("X-Output-Size") long size,
            @RequestHeader("X-Output-Sha256") String sha256, InputStream input) throws IOException {
        validate(attemptId);
        resultCandidateService.upload(attemptId, secret, new ResultCandidateRequest(fingerprint, round, format, size, sha256), input);
        return ResponseEntity.status(201).build();
    }

    @PostMapping("/adopt")
    public ResultCandidateService.Decision adopt(@PathVariable long attemptId, @RequestHeader("X-Recovery-Secret") String secret,
            @RequestBody ResultCandidateRequest request) throws IOException {
        validate(attemptId);
        return resultCandidateService.adopt(attemptId, secret, request);
    }

    @PostMapping("/stopped")
    public ResponseEntity<Void> stopped(@PathVariable long attemptId, @RequestHeader("X-Recovery-Secret") String secret,
            @RequestHeader(value = "X-Recovery-Task-Id", required = false) Long sourceTaskId) {
        validate(attemptId);
        if (sourceTaskId != null) validate(sourceTaskId);
        resultCandidateService.confirmStopped(attemptId, secret, sourceTaskId);
        return ResponseEntity.noContent().build();
    }

    private void validate(long attemptId) {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
    }
}
