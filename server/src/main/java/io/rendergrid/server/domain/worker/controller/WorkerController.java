package io.rendergrid.server.domain.worker.controller;

import io.rendergrid.server.domain.worker.dto.*;
import io.rendergrid.server.domain.worker.service.WorkerService;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class WorkerController {
    private final WorkerService workerService;
    public WorkerController(WorkerService workerService) { this.workerService = workerService; }

    @PostMapping("/internal/workers/register")
    public ResponseEntity<Map<String, Long>> register(@RequestBody RegisterWorkerRequest request) {
        long workerId = workerService.register(request);
        return ResponseEntity.created(URI.create("/api/v1/workers/" + workerId)).body(Map.of("workerId", workerId));
    }

    @PostMapping("/internal/workers/{workerId}/heartbeat")
    public HeartbeatResponse heartbeat(@PathVariable long workerId, @RequestBody HeartbeatRequest request) {
        return workerService.heartbeat(workerId, request);
    }

    @GetMapping("/workers")
    public List<WorkerResponse> getWorkers() { return workerService.getWorkers(); }

    @GetMapping("/workers/{workerId}")
    public WorkerResponse getWorker(@PathVariable long workerId) { return workerService.getWorker(workerId); }
}
