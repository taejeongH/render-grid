package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.task.dto.FailAttemptRequest;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class TaskFailureController {
    private final TaskFailureService taskFailureService;

    public TaskFailureController(TaskFailureService taskFailureService) { this.taskFailureService = taskFailureService; }

    @PostMapping("/internal/attempts/{attemptId}/fail")
    public ResponseEntity<Void> fail(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
                                     @RequestBody FailAttemptRequest request) {
        long parsedWorkerId;
        try {
            if (attemptId < 1 || !workerId.matches("[0-9]+")) throw new NumberFormatException();
            parsedWorkerId = Long.parseLong(workerId);
            if (parsedWorkerId < 1) throw new NumberFormatException();
        } catch (NumberFormatException failure) { throw new BusinessException(CommonErrorCode.INVALID_REQUEST); }
        taskFailureService.fail(attemptId, parsedWorkerId, request);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/jobs/{jobId}/retry")
    public ResponseEntity<Void> retry(@PathVariable long jobId) {
        if (jobId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        taskFailureService.retry(jobId);
        return ResponseEntity.accepted().build();
    }
}
