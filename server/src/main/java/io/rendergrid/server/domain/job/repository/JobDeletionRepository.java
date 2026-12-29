package io.rendergrid.server.domain.job.repository;

import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import java.util.List;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JobDeletionRepository {
    private static final JsonMapper SNAPSHOT_MAPPER = JsonMapper.builder()
            .changeDefaultVisibility(visibility -> visibility.withVisibility(PropertyAccessor.ALL, Visibility.NONE)
                    .withVisibility(PropertyAccessor.FIELD, Visibility.ANY))
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();

    private final JdbcTemplate jdbcTemplate;
    public JobDeletionRepository(JdbcTemplate jdbcTemplate) { this.jdbcTemplate = jdbcTemplate; }

    /**
     * 잠금 전 JPA에서 읽은 상태가 남을 수 있어 삭제 허용 여부를 JDBC로 다시 조회한다.
     */
    public String currentStatus(long jobId) {
        return jdbcTemplate.queryForObject("SELECT status FROM job WHERE id = ?", String.class, jobId);
    }

    public boolean hasPendingStops(long jobId) {
        return jdbcTemplate.queryForObject("""
                SELECT count(*) FROM task_attempt a JOIN task t ON t.id = a.task_id
                WHERE t.job_id = ? AND a.stop_requested_at IS NOT NULL AND a.stop_confirmed_at IS NULL
                """, Long.class, jobId) > 0;
    }

    /**
     * Job의 전체 실행 이력을 조회해 실패·취소된 Attempt 파일도 정리 대상으로 삼는다.
     */
    public List<Long> attemptIds(long jobId) {
        return jdbcTemplate.queryForList("""
                SELECT a.id FROM task_attempt a JOIN task t ON t.id = a.task_id WHERE t.job_id = ?
                """, Long.class, jobId);
    }

    /**
     * 확정 결과의 실제 저장 경로를 조회해 정리 목록에 보존한다.
     */
    public List<String> outputPaths(long jobId) {
        return jdbcTemplate.queryForList("""
                SELECT o.storage_path FROM render_output o JOIN task t ON t.id = o.task_id
                WHERE t.job_id = ? AND o.storage_backend = 'DISK'
                """, String.class, jobId);
    }

    /**
     * Project·Job Lock을 가진 삭제 TX에서 전체 전송 근거를 별도 HELD 소유권으로 인계한다.
     * 삽입 충돌이나 후속 그래프 삭제 실패는 원본 제거까지 함께 롤백한다. 덮어쓰기나 S3 삭제는 하지 않는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void retainResultTransfers(long jobId, long projectId) {
        jdbcTemplate.query("""
                WITH moved AS (
                    DELETE FROM result_transfer transfer
                    USING task
                    WHERE transfer.task_id = task.id AND task.job_id = ?
                    RETURNING transfer.*
                ), retained AS (
                    INSERT INTO held_result_transfer(
                        transfer_id, job_id, project_id, source_snapshot, state, reason, held_at, confirmed_cleanup_target)
                    SELECT moved.id, ?, ?, CASE WHEN output.id IS NULL THEN to_jsonb(moved)
                        ELSE to_jsonb(moved) || jsonb_build_object('confirmed_output', to_jsonb(output)) END,
                        'HELD', 'DOMAIN_DELETION', CURRENT_TIMESTAMP, output.id IS NOT NULL
                    FROM moved
                    LEFT JOIN render_output output ON output.result_transfer_id = moved.id
                    RETURNING source_snapshot, confirmed_cleanup_target
                )
                SELECT (source_snapshot - 'confirmed_output')::text AS transfer_snapshot
                FROM retained
                WHERE confirmed_cleanup_target AND source_snapshot->>'upload_mode' = 'MULTIPART'
                """, row -> {
            // 실제 삽입된 행만 같은 트랜잭션에서 재검증한다. 실패하면 인계와 원행 삭제가 함께 취소된다.
            ResultTransfer transfer = SNAPSHOT_MAPPER.readValue(row.getString("transfer_snapshot"), ResultTransfer.class);
            try {
                if (transfer.getPurpose() == ResultTransfer.Purpose.CANDIDATE) {
                    MultipartEvidence.requireVerifiedCandidateTransfer(transfer);
                } else {
                    MultipartEvidence.requireVerifiedNormalTransfer(transfer);
                }
            } catch (IllegalArgumentException failure) {
                throw new DataIntegrityViolationException("확정 Multipart 전송의 인계 근거가 일치하지 않습니다.", failure);
            }
        }, jobId, jobId, projectId);
    }

    /**
     * 결과 참조와 현재 Attempt의 순환 참조를 먼저 해제한 뒤 자식부터 Job까지 명시적으로 삭제한다.
     */
    public void deleteJobGraph(long jobId) {
        jdbcTemplate.update("DELETE FROM render_output WHERE task_id IN (SELECT id FROM task WHERE job_id = ?)", jobId);
        jdbcTemplate.update("UPDATE task SET current_attempt_id = NULL WHERE job_id = ?", jobId);
        jdbcTemplate.update("DELETE FROM task_attempt WHERE task_id IN (SELECT id FROM task WHERE job_id = ?)", jobId);
        jdbcTemplate.update("DELETE FROM task WHERE job_id = ?", jobId);
        jdbcTemplate.update("DELETE FROM job WHERE id = ?", jobId);
    }

    /**
     * Project 잠금 아래 다른 Job 참조가 남아 있는지 확인해 공유 프로젝트의 삭제를 막는다.
     */
    public boolean hasProjectJobs(long projectId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM job WHERE project_id = ?", Long.class, projectId) > 0;
    }

    /**
     * 마지막 Job 참조가 제거된 Project의 DB 행을 삭제한다.
     */
    public void deleteProject(long projectId) { jdbcTemplate.update("DELETE FROM project WHERE id = ?", projectId); }

    /**
     * 같은 삭제 요청의 파일 정리가 경합하지 않도록 저장된 정리 목록을 일정한 순서로 잠근다.
     */
    public List<DeletionFile> lockFiles(long jobId) {
        return jdbcTemplate.query("""
                SELECT storage_kind, relative_path FROM job_deletion_file
                WHERE job_id = ? ORDER BY storage_kind, relative_path FOR UPDATE
                """, (row, index) -> new DeletionFile(row.getString(1), row.getString(2)), jobId);
    }

    /**
     * 전체 파일 정리가 성공한 트랜잭션에서만 재시도 목록을 제거한다.
     */
    public void clearFiles(long jobId) { jdbcTemplate.update("DELETE FROM job_deletion_file WHERE job_id = ?", jobId); }

    /**
     * DB 삭제와 함께 파일 정리 경로를 기록하며 같은 경로가 반복돼도 목록을 중복 생성하지 않는다.
     */
    public void remember(long jobId, String storageKind, String relativePath) {
        remember(jobId, null, storageKind, relativePath);
    }

    public void remember(long jobId, Long projectId, String storageKind, String relativePath) {
        jdbcTemplate.update("""
                INSERT INTO job_deletion_file(job_id, project_id, storage_kind, relative_path) VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """, jobId, projectId, storageKind, relativePath);
    }

    public List<Long> pendingCleanupIds(long afterId) {
        return jdbcTemplate.queryForList("SELECT DISTINCT job_id FROM job_deletion_file WHERE job_id > ? ORDER BY job_id LIMIT 64", Long.class, afterId);
    }

    public List<Long> projectCleanupIds(long projectId) {
        return jdbcTemplate.queryForList("SELECT DISTINCT job_id FROM job_deletion_file WHERE project_id = ? ORDER BY job_id", Long.class, projectId);
    }

    public record DeletionFile(String storageKind, String relativePath) {}
}
