package io.rendergrid.server.persistence;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "render_output")
public class RenderOutput {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "attempt_id", nullable = false)
    private Long attemptId;

    @Column(name = "storage_path", nullable = false)
    private String storagePath;

    @Column(name = "file_format", nullable = false)
    private String fileFormat;

    @Column(name = "file_size", nullable = false)
    private long fileSize;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected RenderOutput() {}

    public RenderOutput(
            Long taskId,
            Long attemptId,
            String storagePath,
            String fileFormat,
            long fileSize,
            Instant createdAt) {
        this.taskId = taskId;
        this.attemptId = attemptId;
        this.storagePath = storagePath;
        this.fileFormat = fileFormat;
        this.fileSize = fileSize;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public Long getTaskId() { return taskId; }
    public Long getAttemptId() { return attemptId; }
    public String getStoragePath() { return storagePath; }
    public String getFileFormat() { return fileFormat; }
    public long getFileSize() { return fileSize; }
    public Instant getCreatedAt() { return createdAt; }
}
