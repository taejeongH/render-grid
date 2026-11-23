package io.rendergrid.server.domain.project.repository;

import io.rendergrid.server.domain.job.repository.JobDeletionRepository.DeletionFile;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ProjectDeletionRepository {
    private final JdbcTemplate jdbcTemplate;
    public ProjectDeletionRepository(JdbcTemplate jdbcTemplate) { this.jdbcTemplate = jdbcTemplate; }

    public void remember(long projectId, String path) {
        jdbcTemplate.update("""
                INSERT INTO project_deletion_file(project_id, storage_kind, relative_path) VALUES (?, 'PROJECT', ?)
                ON CONFLICT DO NOTHING
                """, projectId, path);
    }

    public List<DeletionFile> lockFiles(long projectId) {
        return jdbcTemplate.query("""
                SELECT storage_kind, relative_path FROM project_deletion_file
                WHERE project_id = ? ORDER BY storage_kind, relative_path FOR UPDATE
                """, (row, index) -> new DeletionFile(row.getString(1), row.getString(2)), projectId);
    }

    public boolean isEmpty(long projectId) { return jdbcTemplate.queryForObject("SELECT count(*) FROM project_deletion_file WHERE project_id = ?", Long.class, projectId) == 0; }

    /** 분석 사용 해제 후 Project의 저장된 상태와 결과도 같은 삭제 트랜잭션에서 제거한다. */
    public void deleteMetadata(long projectId) { jdbcTemplate.update("DELETE FROM metadata_analysis WHERE project_id = ?", projectId); }

    public void clear(long projectId) { jdbcTemplate.update("DELETE FROM project_deletion_file WHERE project_id = ?", projectId); }
}
