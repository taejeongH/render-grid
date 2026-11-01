package io.rendergrid.server.domain.project.entity;

import jakarta.persistence.*;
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

    public Project(String name, String archivePath, Instant createdAt) {
        this.name = name;
        this.archivePath = archivePath;
        this.createdAt = createdAt;
    }

}
