package io.rendergrid.server.domain.output.repository;

import io.rendergrid.server.domain.output.entity.ResultTransfer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

@Repository
public class PutReceiptRepository {
    private final JdbcTemplate jdbcTemplate;

    public PutReceiptRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public record Owner(long jobId, long projectId) {}

    public Owner findOwner(long taskId) {
        return jdbcTemplate.queryForObject("""
                SELECT job.id, job.project_id
                FROM task JOIN job ON job.id = task.job_id
                WHERE task.id = ?
                """, (row, index) -> new Owner(row.getLong(1), row.getLong(2)), taskId);
    }

    // 삭제 시점에 이미 검증된 버전이 있으면 그 근거까지 일치해야 한다.
    public void retain(Owner owner, ResultTransfer transfer, HeadObjectResponse head) {
        var proof = head.checksumTypeAsString() == null
                ? ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT
                : ResultTransfer.VerificationProof.STORAGE_CHECKSUM;
        int updated = jdbcTemplate.update("""
                WITH observation AS (
                    SELECT jsonb_build_object(
                        'version_id', ?, 'storage_checksum_algorithm', 'SHA256',
                        'storage_checksum_type', CAST(? AS text), 'storage_checksum_value', ?,
                        'verification_proof', ?) AS evidence
                )
                UPDATE held_result_transfer
                SET source_snapshot = jsonb_set(source_snapshot, '{late_put_receipt}',
                    evidence || jsonb_build_object('content_length', ?))
                FROM observation
                WHERE transfer_id = ? AND job_id = ? AND project_id = ?
                  AND state = 'HELD' AND reason = 'DOMAIN_DELETION' AND snapshot_schema_version = 1
                  AND source_snapshot @> jsonb_build_object(
                      'id', transfer_id, 'task_id', ?, 'attempt_id', ?, 'execution_round', ?,
                      'purpose', ?, 'input_fingerprint', ?, 'bucket', ?, 'object_key', ?,
                      'expected_size', ?, 'file_format', ?, 'worker_whole_sha256', ?,
                      'storage_target_fingerprint', ?, 'upload_mode', 'PUT', 'multipart_upload_id', NULL)
                  AND source_snapshot->>'upload_authorized_until' IS NOT NULL
                  AND (source_snapshot->'version_id' = 'null'::jsonb OR source_snapshot @> evidence)
                  AND NOT jsonb_exists(source_snapshot, 'late_put_receipt')
                """, head.versionId(), head.checksumTypeAsString(), head.checksumSHA256(), proof.name(),
                head.contentLength(), transfer.getId(), owner.jobId(), owner.projectId(),
                transfer.getTaskId(), transfer.getAttemptId(), transfer.getExecutionRound(),
                transfer.getPurpose().name(), transfer.getInputFingerprint(), transfer.getBucket(), transfer.getObjectKey(),
                transfer.getExpectedSize(), transfer.getFileFormat(), transfer.getWorkerWholeSha256(),
                transfer.getStorageTargetFingerprint());
        // 삭제 인계 전이거나 소유 근거가 다르거나 이미 기록된 경우에는 0건이 정상이다.
        if (updated != 0 && updated != 1) {
            throw new IllegalStateException("단일 PUT 관측의 갱신 건수가 유효하지 않습니다.");
        }
    }
}
