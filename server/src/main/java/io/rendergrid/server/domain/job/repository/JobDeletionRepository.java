package io.rendergrid.server.domain.job.repository;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JobDeletionRepository {
    private final JdbcTemplate jdbcTemplate;
    public JobDeletionRepository(JdbcTemplate jdbcTemplate) { this.jdbcTemplate = jdbcTemplate; }

    public String currentStatus(long jobId) {
        return jdbcTemplate.queryForObject("SELECT status FROM job WHERE id = ?", String.class, jobId);
    }

    public List<Long> attemptIds(long jobId) {
        return jdbcTemplate.queryForList("""
                SELECT a.id FROM task_attempt a JOIN task t ON t.id = a.task_id WHERE t.job_id = ?
                """, Long.class, jobId);
    }

    public List<String> outputPaths(long jobId) {
        return jdbcTemplate.queryForList("""
                SELECT o.storage_path FROM render_output o JOIN task t ON t.id = o.task_id WHERE t.job_id = ?
                """, String.class, jobId);
    }

    public void deleteJobGraph(long jobId) {
        jdbcTemplate.update("DELETE FROM render_output WHERE task_id IN (SELECT id FROM task WHERE job_id = ?)", jobId);
        jdbcTemplate.update("UPDATE task SET current_attempt_id = NULL WHERE job_id = ?", jobId);
        jdbcTemplate.update("DELETE FROM task_attempt WHERE task_id IN (SELECT id FROM task WHERE job_id = ?)", jobId);
        jdbcTemplate.update("DELETE FROM task WHERE job_id = ?", jobId);
        jdbcTemplate.update("DELETE FROM job WHERE id = ?", jobId);
    }

    public boolean hasProjectJobs(long projectId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM job WHERE project_id = ?", Long.class, projectId) > 0;
    }

    public void deleteProject(long projectId) { jdbcTemplate.update("DELETE FROM project WHERE id = ?", projectId); }

    public List<DeletionFile> lockFiles(long jobId) {
        return jdbcTemplate.query("""
                SELECT storage_kind, relative_path FROM job_deletion_file
                WHERE job_id = ? ORDER BY storage_kind, relative_path FOR UPDATE
                """, (row, index) -> new DeletionFile(row.getString(1), row.getString(2)), jobId);
    }

    public void clearFiles(long jobId) { jdbcTemplate.update("DELETE FROM job_deletion_file WHERE job_id = ?", jobId); }

    public void remember(long jobId, String storageKind, String relativePath) {
        jdbcTemplate.update("""
                INSERT INTO job_deletion_file(job_id, storage_kind, relative_path) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING
                """, jobId, storageKind, relativePath);
    }

    public record DeletionFile(String storageKind, String relativePath) {}
}
