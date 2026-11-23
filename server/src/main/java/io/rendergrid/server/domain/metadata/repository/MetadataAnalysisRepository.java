package io.rendergrid.server.domain.metadata.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.Collections;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 접수·실행 세대·성공 결과를 영속화한다. 상태 변경은 상위 서비스의 Project Lock 안에서 수행한다. */
@Repository
public class MetadataAnalysisRepository {
    private final JdbcTemplate jdbcTemplate;

    public MetadataAnalysisRepository(JdbcTemplate jdbcTemplate) { this.jdbcTemplate = jdbcTemplate; }

    public record Analysis(long id, long projectId, String blendFile, String status, int attempts,
            Instant nextAttemptAt, UUID useId, String resultJson, String resultVersion, String errorCode,
            Instant requestedAt, Instant completedAt) {}

    private Analysis map(ResultSet row, int index) throws SQLException {
        Timestamp completed = row.getTimestamp("completed_at");
        return new Analysis(row.getLong("id"), row.getLong("project_id"), row.getString("blend_file"),
                row.getString("status"), row.getInt("attempts"), row.getTimestamp("next_attempt_at").toInstant(),
                row.getObject("use_id", UUID.class), row.getString("result_json"), row.getString("result_version"),
                row.getString("error_code"), row.getTimestamp("requested_at").toInstant(), completed == null ? null : completed.toInstant());
    }

    public Analysis find(long projectId, String blendFile) {
        return jdbcTemplate.query("SELECT * FROM metadata_analysis WHERE project_id = ? AND blend_file = ?", this::map, projectId, blendFile)
                .stream().findFirst().orElse(null);
    }

    public Analysis find(long id) {
        return jdbcTemplate.query("SELECT * FROM metadata_analysis WHERE id = ?", this::map, id).stream().findFirst().orElse(null);
    }

    public Analysis lock(long id) {
        return jdbcTemplate.query("SELECT * FROM metadata_analysis WHERE id = ? FOR UPDATE", this::map, id).stream().findFirst().orElse(null);
    }

    /** 명시적 재접수는 이전 성공 결과를 보존한 채 실행 횟수만 초기화한다. */
    public void enqueue(long projectId, String blendFile, Instant now) {
        jdbcTemplate.update("""
                INSERT INTO metadata_analysis(project_id, blend_file, status, requested_at, next_attempt_at)
                VALUES (?, ?, 'PENDING', ?, ?)
                ON CONFLICT (project_id, blend_file) DO UPDATE
                SET status = 'PENDING', attempts = 0, error_code = NULL, use_id = NULL,
                    requested_at = EXCLUDED.requested_at, next_attempt_at = EXCLUDED.next_attempt_at
                """, projectId, blendFile, Timestamp.from(now), Timestamp.from(now));
    }

    /** DB에서 실행 가능한 수만 조회하므로 대기열 전체를 메모리에 적재하지 않는다. */
    public List<Long> pending(Instant now, int limit) {
        return jdbcTemplate.queryForList("""
                SELECT a.id FROM metadata_analysis a JOIN project p ON p.id = a.project_id
                WHERE a.status = 'PENDING' AND a.next_attempt_at <= ? AND p.deletion_requested_at IS NULL
                ORDER BY a.next_attempt_at, a.id LIMIT ?
                """, Long.class, Timestamp.from(now), limit);
    }

    public List<Long> running(long afterId, int limit) {
        return jdbcTemplate.queryForList("SELECT id FROM metadata_analysis WHERE status = 'ANALYZING' AND id > ? ORDER BY id LIMIT ?",
                Long.class, afterId, limit);
    }

    /** 종료 미확인 실행과 제출 직후 아직 점유 전인 작업도 슬롯에 포함하며 중복 계산하지 않는다. */
    public long occupiedSlots(Set<Long> submitted) {
        String submittedClause = submitted.isEmpty() ? "" : " OR id IN (" + String.join(",", Collections.nCopies(submitted.size(), "?")) + ")";
        long analyses = jdbcTemplate.queryForObject("SELECT count(*) FROM metadata_analysis WHERE status = 'ANALYZING'" + submittedClause,
                Long.class, submitted.toArray());
        long unlinked = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM project_analysis_use u
                WHERE NOT EXISTS (SELECT 1 FROM metadata_analysis a WHERE a.use_id = u.id)
                """, Long.class);
        return analyses + unlinked;
    }

    public void start(long id, UUID useId) {
        jdbcTemplate.update("UPDATE metadata_analysis SET status = 'ANALYZING', attempts = attempts + 1, use_id = ?, error_code = NULL WHERE id = ?", useId, id);
    }

    /** 세대가 일치하는 결과만 반영해 삭제·재접수 이후의 늦은 완료가 새 상태를 덮어쓰지 못하게 한다. */
    public void complete(long id, UUID useId, String result, String version, Instant now) {
        jdbcTemplate.update("""
                UPDATE metadata_analysis SET status = 'READY', use_id = NULL, result_json = ?, result_version = ?,
                    completed_at = ?, error_code = NULL WHERE id = ? AND use_id = ?
                """, result, version, Timestamp.from(now), id, useId);
    }

    public void fail(long id, UUID useId, String code, boolean retry, Instant next) {
        jdbcTemplate.update("""
                UPDATE metadata_analysis SET status = ?, use_id = NULL, error_code = ?, next_attempt_at = ?
                WHERE id = ? AND use_id = ?
                """, retry ? "PENDING" : "FAILED", code, Timestamp.from(next), id, useId);
    }
}
