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

}
