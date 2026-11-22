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

    @Column(name = "render_memory_limit_bytes")
    private Long renderMemoryLimitBytes;

    /** 등록 시에만 설정하며 물리 RAM과 구분한다. */
    public void configureRenderMemory(Long limitBytes) { this.renderMemoryLimitBytes = limitBytes; }

    /** 메모리 부족 이후의 Task에는 예산을 미보고한 Worker를 사용하지 않는다. */
    public boolean supportsRenderBudget(Long minimumBytes) {
        return minimumBytes == null || renderMemoryLimitBytes != null && renderMemoryLimitBytes >= minimumBytes;
    }

    @Column(name = "last_heartbeat_at", nullable = true)
    private Instant lastHeartbeatAt;

    @Column(name = "idle_since")
    private Instant idleSince;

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

    /**
     * 마지막 Heartbeat가 없으면 등록 시각을 기준으로 무응답 임계값 도달 여부를 판정한다.
     */
    public boolean isUnresponsive(Instant now, Duration threshold) {
        Instant lastSeen = lastHeartbeatAt == null ? createdAt : lastHeartbeatAt;
        return !lastSeen.plus(threshold).isAfter(now);
    }

    /**
     * 최초 Heartbeat 이후 신선한 생존 정보와 슬롯 1이 있는 Worker만 할당 후보로 허용한다.
     * 서버에 남은 활성 Attempt 유무는 호출 서비스가 별도로 검사한다.
     */
    public boolean canClaim(Instant now, Duration threshold) {
        return lastHeartbeatAt != null && status != WorkerStatus.OFFLINE
                && !isUnresponsive(now, threshold) && Integer.valueOf(1).equals(availableSlots);
    }

    /**
     * Worker를 OFFLINE으로 표시하고 슬롯을 닫되 활성 Attempt의 실행 권한은 회수하지 않는다.
     */
    public void markOffline() {
        idleSince = null;
        status = WorkerStatus.OFFLINE;
        availableSlots = 0;
    }

    /**
     * 할당 트랜잭션에서 단일 실행 슬롯을 점유한다.
     */
    public void occupySlot() {
        idleSince = null;
        availableSlots = 0;
        status = WorkerStatus.BUSY;
    }

    /**
     * 서버 수신 시각과 최근 자원을 기록하고 보고된 슬롯으로 생존 상태를 갱신한다.
     * 미인정 실행을 포함해 실행이 남았으면 슬롯을 닫아 신규 할당을 차단한다.
     */
    public void recordHeartbeat(int availableSlots, Double cpuUsagePercent, Long memoryAvailableBytes,
                                boolean hasCurrentAttempt, Instant now, Duration offlineThreshold) {
        boolean wasAvailable = status == WorkerStatus.IDLE && Integer.valueOf(1).equals(this.availableSlots)
                && !isUnresponsive(now, offlineThreshold);
        this.availableSlots = hasCurrentAttempt ? 0 : availableSlots;
        // 신선한 반복 보고는 순서를 유지하되 감지 서비스의 OFFLINE 전이 전이라도 무응답 기간은 끊어 계산한다.
        if (this.availableSlots == 1) {
            if (!wasAvailable || idleSince == null) idleSince = now;
        } else idleSince = null;
        this.cpuUsagePercent = cpuUsagePercent;
        this.memoryAvailableBytes = memoryAvailableBytes;
        this.status = this.availableSlots == 1 ? WorkerStatus.IDLE : WorkerStatus.BUSY;
        this.lastHeartbeatAt = now;
    }

}
