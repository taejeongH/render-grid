package io.rendergrid.server.domain.worker.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.time.Duration;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "worker")
public class Worker {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "status", nullable = false)
    @Enumerated(EnumType.STRING)
    private WorkerStatus status;

    private Integer availableSlots;
    private Double cpuUsagePercent;
    private Long memoryAvailableBytes;

    @Column(name = "cpu_cores", nullable = true)
    private Integer cpuCores;

    @Column(name = "memory_bytes", nullable = true)
    private Long memoryBytes;

    @Column(name = "last_heartbeat_at", nullable = true)
    private Instant lastHeartbeatAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public Worker(
            String name,
            WorkerStatus status,
            Integer cpuCores,
            Long memoryBytes,
            Instant lastHeartbeatAt,
            Instant createdAt) {
        this.name = name;
        this.status = status;
        this.cpuCores = cpuCores;
        this.memoryBytes = memoryBytes;
        this.lastHeartbeatAt = lastHeartbeatAt;
        this.createdAt = createdAt;
    }

    public boolean isUnresponsive(Instant now, Duration threshold) {
        Instant lastSeen = lastHeartbeatAt == null ? createdAt : lastHeartbeatAt;
        return !lastSeen.plus(threshold).isAfter(now);
    }

    public boolean canClaim(Instant now, Duration threshold) {
        return lastHeartbeatAt != null && status != WorkerStatus.OFFLINE
                && !isUnresponsive(now, threshold) && Integer.valueOf(1).equals(availableSlots);
    }

    public void markOffline() {
        status = WorkerStatus.OFFLINE;
        availableSlots = 0;
    }

    public void occupySlot() {
        availableSlots = 0;
        status = WorkerStatus.BUSY;
    }

    public void recordHeartbeat(int availableSlots, Double cpuUsagePercent, Long memoryAvailableBytes,
                                boolean hasCurrentAttempt, Instant now) {
        this.availableSlots = hasCurrentAttempt ? 0 : availableSlots;
        this.cpuUsagePercent = cpuUsagePercent;
        this.memoryAvailableBytes = memoryAvailableBytes;
        this.status = this.availableSlots == 1 ? WorkerStatus.IDLE : WorkerStatus.BUSY;
        this.lastHeartbeatAt = now;
    }

}
