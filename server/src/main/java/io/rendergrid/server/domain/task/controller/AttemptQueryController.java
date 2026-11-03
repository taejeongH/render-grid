package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.domain.task.dto.AttemptResponse;
import io.rendergrid.server.domain.task.service.AttemptQueryService;
import java.io.IOException;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}/tasks/{taskId}/attempts")
public class AttemptQueryController {
    private final AttemptQueryService attemptQueryService;

    public AttemptQueryController(AttemptQueryService attemptQueryService) { this.attemptQueryService = attemptQueryService; }

    @GetMapping
    public PageResponse<AttemptResponse> getAttempts(@PathVariable long jobId, @PathVariable long taskId, Pageable pageable) {
        return attemptQueryService.getAttempts(jobId, taskId, pageable);
    }

    @GetMapping("/{attemptId}/log")
    public AttemptQueryService.LogResponse getLog(@PathVariable long jobId, @PathVariable long taskId,
                                                @PathVariable long attemptId) throws IOException {
        return attemptQueryService.getLog(jobId, taskId, attemptId);
    }
}
