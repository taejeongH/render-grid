package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.task.dto.AttemptResponse;
import io.rendergrid.server.domain.task.dto.TaskResponse;
import io.rendergrid.server.domain.task.service.AttemptQueryService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.task.service.TaskService;
import java.io.IOException;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}")
public class TaskController {
    private final TaskService taskService;
    private final AttemptQueryService attemptQueryService;
    private final TaskFailureService taskFailureService;
    private final TaskCancellationService taskCancellationService;

    public TaskController(TaskService taskService, AttemptQueryService attemptQueryService,
                          TaskFailureService taskFailureService, TaskCancellationService taskCancellationService) {
        this.taskService = taskService;
        this.attemptQueryService = attemptQueryService;
        this.taskFailureService = taskFailureService;
        this.taskCancellationService = taskCancellationService;
    }

    @GetMapping("/tasks")
    public PageResponse<TaskResponse> getTasks(@PathVariable long jobId, Pageable pageable) {
        return taskService.getTasks(jobId, pageable);
    }

    @GetMapping("/tasks/{taskId}/attempts")
    public PageResponse<AttemptResponse> getAttempts(@PathVariable long jobId, @PathVariable long taskId, Pageable pageable) {
        return attemptQueryService.getAttempts(jobId, taskId, pageable);
    }

    @GetMapping("/tasks/{taskId}/attempts/{attemptId}/log")
    public AttemptQueryService.LogResponse getLog(@PathVariable long jobId, @PathVariable long taskId,
                                                @PathVariable long attemptId) throws IOException {
        return attemptQueryService.getLog(jobId, taskId, attemptId);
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
