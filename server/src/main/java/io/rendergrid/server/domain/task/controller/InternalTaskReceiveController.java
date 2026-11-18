package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.domain.task.dto.ReceiveTaskRequest;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.domain.task.service.TaskReceiveService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;

@RestController
@RequestMapping("/api/v1/internal/tasks/receive")
public class InternalTaskReceiveController {
    private final TaskReceiveService taskReceiveService;

    public InternalTaskReceiveController(TaskReceiveService taskReceiveService) {
        this.taskReceiveService = taskReceiveService;
    }

    @PostMapping
    public DeferredResult<ResponseEntity<ReceiveTaskResponse>> receive(@RequestHeader("X-Worker-Id") String workerId,
                                                                      @RequestBody ReceiveTaskRequest request) {
        return taskReceiveService.receive(WorkerIdParser.parse(workerId), request.requestId());
    }

    @DeleteMapping("/{requestId}")
    public ResponseEntity<Void> cancel(@RequestHeader("X-Worker-Id") String workerId, @PathVariable String requestId) {
        boolean cancelled = taskReceiveService.cancel(WorkerIdParser.parse(workerId), ReceiveTaskRequest.parseId(requestId));
        return ResponseEntity.noContent().header("X-Receive-Disposition", cancelled ? "CANCELLED" : "NOT_FOUND").build();
    }
}
