package io.rendergrid.server.domain.job.entity;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "job")
public class Job {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "blend_file_path", nullable = false)
    private String blendFilePath;

    @Column(name = "scene_name", nullable = false)
    private String sceneName;

    @Column(name = "start_frame", nullable = false)
    private int startFrame;

    @Column(name = "end_frame", nullable = false)
    private int endFrame;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private JobStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "started_at", nullable = true)
    private Instant startedAt;

    @Column(name = "finished_at", nullable = true)
    private Instant finishedAt;

    public Job(
            Long projectId,
            String blendFilePath,
            String sceneName,
            int startFrame,
            int endFrame,
            JobStatus status,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt) {
        this.projectId = projectId;
        this.blendFilePath = blendFilePath;
        this.sceneName = sceneName;
        this.startFrame = startFrame;
        this.endFrame = endFrame;
        this.status = status;
        this.createdAt = createdAt;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
    }

    public void requestCancellation() {
        if (status != JobStatus.PENDING && status != JobStatus.RUNNING) {
            throw new IllegalStateException("대기 또는 실행 중인 Job만 취소를 시작할 수 있습니다.");
        }
        status = JobStatus.CANCELLING;
    }

    public void aggregateStatus(TaskCounts taskCounts, Instant changedAt) {
        JobStatus nextStatus = taskCounts.aggregate(status);
        if (nextStatus == status) return;
        boolean allowed = switch (status) {
            case PENDING -> nextStatus == JobStatus.RUNNING;
            case RUNNING -> nextStatus == JobStatus.COMPLETED || nextStatus == JobStatus.PARTIALLY_COMPLETED || nextStatus == JobStatus.FAILED;
            case PARTIALLY_COMPLETED, FAILED -> nextStatus == JobStatus.RUNNING;
            case CANCELLING -> nextStatus == JobStatus.CANCELLED;
            case COMPLETED, CANCELLED -> false;
        };
        if (!allowed) throw new IllegalStateException("정의되지 않은 Job 상태 전이입니다.");
        if (nextStatus == JobStatus.RUNNING && startedAt == null) startedAt = changedAt;
        finishedAt = switch (nextStatus) {
            case COMPLETED, PARTIALLY_COMPLETED, FAILED, CANCELLED -> changedAt;
            default -> null;
        };
        status = nextStatus;
    }
}
