package io.rendergrid.server.domain.project.repository;

import io.rendergrid.server.domain.project.entity.Project;
import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProjectRepository extends JpaRepository<Project, Long> {
    @Query("select project.id from Project project where project.deletionRequestedAt is not null order by project.id")
    List<Long> findDeletingIds();
    @Query("select count(job) from Job job where job.projectId = :projectId")
    long countJobs(@Param("projectId") long projectId);

    @Query(value = "SELECT count(*) FROM project_analysis_use WHERE project_id = :projectId", nativeQuery = true)
    long countAnalyses(@Param("projectId") long projectId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select project from Project project where project.id = :projectId")
    Optional<Project> findByIdForUpdate(@Param("projectId") long projectId);
}
