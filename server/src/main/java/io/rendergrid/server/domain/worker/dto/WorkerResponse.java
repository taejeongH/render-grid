package io.rendergrid.server.domain.worker.dto;

import io.rendergrid.server.domain.worker.entity.WorkerStatus;
import java.time.Instant;
import java.util.List;

public record WorkerResponse(long id, String name, WorkerStatus status, Integer cpuCores, Long memoryBytes,
                             Integer availableSlots, Double cpuUsagePercent, Long memoryAvailableBytes,
                             Instant lastHeartbeatAt, Instant createdAt, List<ActiveTask> activeTasks, Long renderMemoryLimitBytes) {
    public record ActiveTask(long jobId, long taskId, long attemptId, int frameNumber, Instant leaseExpiresAt) {}
}
