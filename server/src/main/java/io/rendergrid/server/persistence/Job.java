package io.rendergrid.server.persistence;

import jakarta.persistence.*;
import java.time.Instant;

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

    protected Job() {}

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

    public Long getId() { return id; }
    public Long getProjectId() { return projectId; }
    public String getBlendFilePath() { return blendFilePath; }
    public String getSceneName() { return sceneName; }
    public int getStartFrame() { return startFrame; }
    public int getEndFrame() { return endFrame; }
    public JobStatus getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
}
