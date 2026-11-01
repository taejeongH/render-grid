package io.rendergrid.server.domain.project.repository;

import io.rendergrid.server.domain.project.entity.Project;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ProjectRepository extends JpaRepository<Project, Long> {
}
