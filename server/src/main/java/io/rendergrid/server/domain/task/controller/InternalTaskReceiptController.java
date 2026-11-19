package io.rendergrid.server.domain.task.controller;

import io.rendergrid.server.common.web.WorkerIdParser;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.task.dto.ReceiveConfirmationRequest;
import io.rendergrid.server.domain.task.service.TaskDeliveryService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/internal/attempts")
public class InternalTaskReceiptController {
    private final TaskDeliveryService taskDeliveryService;
    public InternalTaskReceiptController(TaskDeliveryService taskDeliveryService) { this.taskDeliveryService = taskDeliveryService; }

    @PostMapping("/{attemptId}/received")
    public ResponseEntity<Void> confirm(@PathVariable long attemptId, @RequestHeader("X-Worker-Id") String workerId,
            @RequestHeader("X-Recovery-Secret") String secret, @RequestBody ReceiveConfirmationRequest request) {
        if (attemptId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        taskDeliveryService.confirm(attemptId, WorkerIdParser.parse(workerId), secret, request);
        return ResponseEntity.noContent().build();
    }
}
