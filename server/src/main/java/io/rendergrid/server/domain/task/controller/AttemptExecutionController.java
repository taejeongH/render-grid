package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.task.dto.ExecutionReportRequest;
import io.rendergrid.server.domain.task.service.AttemptExecutionService;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/internal/attempts/{attemptId}")
public class AttemptExecutionController {
    private final AttemptExecutionService attemptExecutionService;

    public AttemptExecutionController(AttemptExecutionService attemptExecutionService) {
        this.attemptExecutionService = attemptExecutionService;
    }

    @PostMapping("/execution")
    public ResponseEntity<Void> report(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
                                       @RequestBody ExecutionReportRequest request) {
        attemptExecutionService.report(attemptId, parseWorkerId(attemptId, workerId), request);
        return ResponseEntity.noContent().build();
    }

    @PutMapping(value = "/log", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Void> log(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
                                    InputStream input) throws IOException {
        attemptExecutionService.storeLog(attemptId, parseWorkerId(attemptId, workerId), input);
        return ResponseEntity.noContent().build();
    }

    private long parseWorkerId(long attemptId, String workerId) {
        try {
            if (attemptId < 1 || !workerId.matches("[0-9]+")) throw new NumberFormatException();
            long parsed = Long.parseLong(workerId);
            if (parsed < 1) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException failure) { throw new BusinessException(CommonErrorCode.INVALID_REQUEST); }
    }
}
