package io.rendergrid.server.domain.project.entity;

import jakarta.persistence.*;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "project")
public class Project {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "archive_path", nullable = false)
    private String archivePath;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "deletion_requested_at")
    private Instant deletionRequestedAt;

    @Column(name = "deletion_prepared", nullable = false)
    private boolean deletionPrepared;

    public void prepareDeletion() { deletionPrepared = true; }

    public boolean isDeleting() { return deletionRequestedAt != null; }

    /** 삭제 요청은 반복돼도 최초 시각을 보존한다. */
    public void requestDeletion(Instant now) {
        if (deletionRequestedAt == null) deletionRequestedAt = now;
    }

    public void requireActive() {
        if (isDeleting()) throw new BusinessException(ProjectErrorCode.PROJECT_DELETING);
    }

    public Project(String name, String archivePath, Instant createdAt) {
        this.name = name;
        this.archivePath = archivePath;
        this.createdAt = createdAt;
    }

}
