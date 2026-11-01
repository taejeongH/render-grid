package io.rendergrid.server.persistence;

import jakarta.persistence.*;
import java.time.Instant;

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

    protected Project() {}

    public Project(String name, String archivePath, Instant createdAt) {
        this.name = name;
        this.archivePath = archivePath;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public String getName() { return name; }
    public String getArchivePath() { return archivePath; }
    public Instant getCreatedAt() { return createdAt; }
}
