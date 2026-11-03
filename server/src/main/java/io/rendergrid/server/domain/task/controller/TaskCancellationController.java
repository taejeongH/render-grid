package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class TaskCancellationController {
    private final TaskCancellationService taskCancellationService;

    public TaskCancellationController(TaskCancellationService taskCancellationService) {
        this.taskCancellationService = taskCancellationService;
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public ResponseEntity<Void> cancel(@PathVariable long jobId) {
        if (jobId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        taskCancellationService.cancel(jobId);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/internal/attempts/{attemptId}/cancelled")
    public ResponseEntity<Void> confirm(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId) {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        long parsedWorkerId = WorkerIdParser.parse(workerId);
        taskCancellationService.confirm(attemptId, parsedWorkerId);
        return ResponseEntity.noContent().build();
    }
}
