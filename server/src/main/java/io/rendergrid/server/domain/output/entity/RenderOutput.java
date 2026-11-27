package io.rendergrid.server.domain.output.entity;

import jakarta.persistence.*;
import io.rendergrid.server.domain.output.model.ResultLocator;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "render_output")
public class RenderOutput {
    @Column(name = "adopted_at")
    private Instant adoptedAt;
    @Column(name = "sha256")
    private String sha256;

    public void recordAdoption(String hash, Instant now) {
        sha256 = hash;
        adoptedAt = now;
    }
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "attempt_id", nullable = false)
    private Long attemptId;

    // S3 reader와 정리 계약이 연결되기 전에는 확정 결과를 DISK로만 제한한다.
    @Enumerated(EnumType.STRING)
    @Column(name = "storage_backend", nullable = false)
    private ResultStorageBackend storageBackend = ResultStorageBackend.DISK;

    @Column(name = "storage_path", nullable = false)
    private String storagePath;

    @Column(name = "file_format", nullable = false)
    private String fileFormat;

    @Column(name = "file_size", nullable = false)
    private long fileSize;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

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

    public ResultLocator locator() { return ResultLocator.disk(storagePath); }

}
