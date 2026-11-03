package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.domain.output.dto.CompleteOutputRequest;
import io.rendergrid.server.domain.output.dto.CompleteOutputResponse;
import io.rendergrid.server.domain.output.service.OutputService;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/internal/attempts/{attemptId}")
public class OutputController {
    private final OutputService outputService;

    public OutputController(OutputService outputService) { this.outputService = outputService; }

    @PutMapping(value = "/output", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Void> upload(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
                                       InputStream input) throws IOException {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        outputService.upload(attemptId, WorkerIdParser.parse(workerId), input);
        return ResponseEntity.status(201).build();
    }

    @PostMapping("/complete")
    public CompleteOutputResponse complete(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
                                            @RequestBody CompleteOutputRequest request) throws IOException {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        return outputService.complete(attemptId, WorkerIdParser.parse(workerId), request);
    }
}
