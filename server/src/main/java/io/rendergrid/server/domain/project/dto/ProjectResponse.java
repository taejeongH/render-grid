package io.rendergrid.server.domain.project.dto;

import io.rendergrid.server.domain.project.entity.Project;
import java.time.Instant;
import java.util.List;

public record ProjectResponse(Long id, String name, List<String> blendFiles, Instant createdAt) {
    public static ProjectResponse from(Project project, List<String> blendFiles) {
        return new ProjectResponse(project.getId(), project.getName(), blendFiles, project.getCreatedAt());
    }
}
