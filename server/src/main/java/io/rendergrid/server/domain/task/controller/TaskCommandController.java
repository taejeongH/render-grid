package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}")
public class TaskCommandController {
    private final TaskFailureService taskFailureService;
    private final TaskCancellationService taskCancellationService;

    public TaskCommandController(TaskFailureService taskFailureService, TaskCancellationService taskCancellationService) {
        this.taskFailureService = taskFailureService;
        this.taskCancellationService = taskCancellationService;
    }

    @PostMapping("/retry")
    public ResponseEntity<Void> retry(@PathVariable long jobId) {
        if (jobId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        taskFailureService.retry(jobId);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/cancel")
    public ResponseEntity<Void> cancel(@PathVariable long jobId) {
        if (jobId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        taskCancellationService.cancel(jobId);
        return ResponseEntity.accepted().build();
    }
}
