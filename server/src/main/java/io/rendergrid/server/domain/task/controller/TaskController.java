package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.domain.task.dto.TaskResponse;
import io.rendergrid.server.domain.task.service.TaskService;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}/tasks")
public class TaskController {
    private final TaskService taskService;

    public TaskController(TaskService taskService) { this.taskService = taskService; }

    @GetMapping
    public PageResponse<TaskResponse> getTasks(@PathVariable long jobId, Pageable pageable) {
        return taskService.getTasks(jobId, pageable);
    }
}
