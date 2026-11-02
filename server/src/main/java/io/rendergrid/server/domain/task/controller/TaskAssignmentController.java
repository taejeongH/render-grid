package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.task.dto.ClaimTaskRequest;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/internal")
public class TaskAssignmentController {
    private final TaskAssignmentService taskAssignmentService;

    public TaskAssignmentController(TaskAssignmentService taskAssignmentService) {
        this.taskAssignmentService = taskAssignmentService;
    }

    @PostMapping("/tasks/claim")
    public ResponseEntity<ClaimTaskResponse> claim(@RequestBody ClaimTaskRequest request) {
        return taskAssignmentService.claim(request.workerId()).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/attempts/{attemptId}/start")
    public ResponseEntity<Void> start(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId) {
        long parsedWorkerId;
        try {
            if (!workerId.matches("[0-9]+")) throw new NumberFormatException();
            parsedWorkerId = Long.parseLong(workerId);
        } catch (NumberFormatException failure) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        if (attemptId < 1 || parsedWorkerId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        taskAssignmentService.start(attemptId, parsedWorkerId);
        return ResponseEntity.noContent().build();
    }
}
