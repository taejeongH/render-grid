package io.rendergrid.server.domain.worker.entity;

import jakarta.persistence.*;
import java.time.Instant;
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
    private String status;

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
            String status,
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

}
