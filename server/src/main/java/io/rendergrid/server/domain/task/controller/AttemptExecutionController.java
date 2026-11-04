package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.domain.task.dto.ExecutionReportRequest;
import io.rendergrid.server.domain.task.dto.FailAttemptRequest;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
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
    private final TaskFailureService taskFailureService;
    private final TaskCancellationService taskCancellationService;

    public AttemptExecutionController(AttemptExecutionService attemptExecutionService,
                                      TaskFailureService taskFailureService,
                                      TaskCancellationService taskCancellationService) {
        this.attemptExecutionService = attemptExecutionService;
        this.taskFailureService = taskFailureService;
        this.taskCancellationService = taskCancellationService;
    }

    @PostMapping("/execution")
    public ResponseEntity<Void> report(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
                                       @RequestBody ExecutionReportRequest request) {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        attemptExecutionService.report(attemptId, WorkerIdParser.parse(workerId), request);
        return ResponseEntity.noContent().build();
    }

    @PutMapping(value = "/log", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Void> log(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
                                    InputStream input) throws IOException {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        attemptExecutionService.storeLog(attemptId, WorkerIdParser.parse(workerId), input);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/fail")
    public ResponseEntity<Void> fail(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
                                     @RequestBody FailAttemptRequest request) {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        long parsedWorkerId = WorkerIdParser.parse(workerId);
        taskFailureService.fail(attemptId, parsedWorkerId, request);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/cancelled")
    public ResponseEntity<Void> confirm(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId) {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        long parsedWorkerId = WorkerIdParser.parse(workerId);
        taskCancellationService.confirm(attemptId, parsedWorkerId);
        return ResponseEntity.noContent().build();
    }
}
