package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.domain.task.dto.TaskResponse;
import io.rendergrid.server.domain.task.dto.AttemptResponse;
import io.rendergrid.server.domain.task.service.AttemptQueryService;
import io.rendergrid.server.domain.task.service.TaskService;
import java.io.IOException;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}/tasks")
public class TaskQueryController {
    private final TaskService taskService;
    private final AttemptQueryService attemptQueryService;

    public TaskQueryController(TaskService taskService, AttemptQueryService attemptQueryService) {
        this.taskService = taskService;
        this.attemptQueryService = attemptQueryService;
    }

    @GetMapping
    public PageResponse<TaskResponse> getTasks(@PathVariable long jobId, Pageable pageable) {
        return taskService.getTasks(jobId, pageable);
    }

    @GetMapping("/{taskId}/attempts")
    public PageResponse<AttemptResponse> getAttempts(@PathVariable long jobId, @PathVariable long taskId, Pageable pageable) {
        return attemptQueryService.getAttempts(jobId, taskId, pageable);
    }

    @GetMapping("/{taskId}/attempts/{attemptId}/log")
    public AttemptQueryService.LogResponse getLog(@PathVariable long jobId, @PathVariable long taskId,
                                                @PathVariable long attemptId) throws IOException {
        return attemptQueryService.getLog(jobId, taskId, attemptId);
    }
}
