package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HexFormat;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class ResultTransferIntegrationTest {
    @Test void persistsExactS3LocatorAndProtectsLiveOutputTransferFromRemoval() {
        var transfer = transfer(fixture(jdbcTemplate)); Instant now = Instant.now();
        transfer.recordPutAuthorization("c".repeat(64), now.plusSeconds(60), now);
        transfer.recordAuthorizedPutVerification("exact-v1", Base64.getEncoder().encodeToString(HexFormat.of().parseHex(transfer.getWorkerWholeSha256())), now);
        resultTransferRepository.saveAndFlush(transfer);
        var outputs = context.getBean(RenderOutputRepository.class);
        var output = outputs.saveAndFlush(RenderOutput.verifiedS3(transfer, now));
        var restored = outputs.findById(output.getId()).orElseThrow();
        assertEquals(ResultStorageBackend.S3, restored.getStorageBackend()); assertNull(restored.getStoragePath());
        assertEquals("exact-v1", restored.locator().versionId()); assertEquals(transfer.getId(), restored.getResultTransferId());
        assertEquals(ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT, restored.getVerificationProof());
        assertNull(restored.getStorageChecksumType());
        assertThrows(DataIntegrityViolationException.class, () -> jdbcTemplate.update("DELETE FROM result_transfer WHERE id=?", transfer.getId()));
        assertThrows(DataIntegrityViolationException.class, () -> jdbcTemplate.update("UPDATE render_output SET storage_path='not-a-disk-path' WHERE id=?", output.getId()));
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, transfer.getId()));
        long jobId = jdbcTemplate.queryForObject("SELECT job_id FROM task WHERE id=?", Long.class, transfer.getTaskId());
        long projectId = context.getBean(JobRepository.class).findProjectId(jobId).orElseThrow();
        RuntimeException failure = assertThrows(RuntimeException.class, () -> transactionTemplate.executeWithoutResult(status -> {
            context.getBean(ProjectRepository.class).findByIdForUpdate(projectId);
            context.getBean(JobRepository.class).findByIdForUpdate(jobId);
            context.getBean(JobDeletionRepository.class).retainResultTransfers(jobId, projectId);
        }));
        Throwable cause = failure;
        while (cause != null && !(cause instanceof SQLException)) cause = cause.getCause();
        assertNotNull(cause); assertEquals("23503", ((SQLException) cause).getSQLState());
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, transfer.getId()));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, transfer.getId()));
    }
    private static final String SCHEMA = "rg_transfer_" + UUID.randomUUID().toString().replace("-", "");
    private static ConfigurableApplicationContext context;
    private static JdbcTemplate jdbcTemplate;
    private static ResultTransferRepository resultTransferRepository;
    private static TransactionTemplate transactionTemplate;

    @BeforeAll static void start() throws Exception {
        var directory = Files.createTempDirectory("rendergrid-transfer-");
        context = new SpringApplicationBuilder(ServerApplication.class).web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("transfer-test", Map.ofEntries(
                        Map.entry("rendergrid.worker.api-token", "isolated-test"),
                        Map.entry("rendergrid.worker.detection-enabled", "false"),
                        Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")),
                        Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                        Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                        Map.entry("spring.datasource.hikari.schema", SCHEMA),
                        Map.entry("spring.flyway.default-schema", SCHEMA),
                        Map.entry("spring.jpa.properties.hibernate.default_schema", SCHEMA),
                        Map.entry("rendergrid.projects-directory", directory.resolve("projects").toString()),
                        Map.entry("rendergrid.outputs-directory", directory.resolve("outputs").toString()),
                        Map.entry("rendergrid.analysis-directory", directory.resolve("analysis").toString())
                )))).run();
        jdbcTemplate = context.getBean(JdbcTemplate.class);
        resultTransferRepository = context.getBean(ResultTransferRepository.class);
        transactionTemplate = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    }
    @AfterAll static void stop() {
        if (context != null) {
            try { jdbcTemplate.execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }
            finally { context.close(); }
        }
    }

    @Test void upgradeDoesNotPromoteHistoricalConfirmedSnapshots() {
        String schema = "rg_cleanup_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        String url = System.getenv("TEST_DB_URL"), username = System.getenv("TEST_DB_USERNAME"), password = System.getenv("TEST_DB_PASSWORD");
        var isolated = new JdbcTemplate(new DriverManagerDataSource(
                url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, username, password));
        try {
            Flyway.configure().dataSource(url, username, password).schemas(schema).defaultSchema(schema).target("21").load().migrate();
            UUID id = UUID.randomUUID();
            isolated.update("""
                    INSERT INTO held_result_transfer(transfer_id, job_id, project_id, source_snapshot, state, reason, held_at)
                    VALUES (?, 1, 1, jsonb_build_object('id', ?, 'confirmed_output', jsonb_build_object('result_transfer_id', ?)),
                            'HELD', 'DOMAIN_DELETION', now())
                    """, id, id, id);
            String before = isolated.queryForObject("SELECT source_snapshot::text FROM held_result_transfer", String.class);
            Flyway.configure().dataSource(url, username, password).schemas(schema).defaultSchema(schema).load().migrate();
            assertEquals(before, isolated.queryForObject("SELECT source_snapshot::text FROM held_result_transfer", String.class));
            assertEquals(0L, isolated.queryForObject("SELECT count(*) FROM confirmed_output_cleanup", Long.class));
            assertThrows(DataIntegrityViolationException.class,
                    () -> isolated.update("UPDATE held_result_transfer SET confirmed_cleanup_target=true"));
        } finally {
            isolated.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test void upgradesV18WithoutChangingLegacyPathsAndRefusesMixedS3Outputs() {
        String schema = "rg_transfer_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        String url = System.getenv("TEST_DB_URL"), username = System.getenv("TEST_DB_USERNAME"), password = System.getenv("TEST_DB_PASSWORD");
        JdbcTemplate upgradeJdbcTemplate = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
        // 연결별 search_path에 의존하지 않고 전용 스키마를 URL로 고정한다.
        try {
            Flyway.configure().dataSource(url, username, password).schemas(schema).defaultSchema(schema).target("18").load().migrate();
            String schemaUrl = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
            upgradeJdbcTemplate = new JdbcTemplate(new DriverManagerDataSource(schemaUrl, username, password));
            long[] fixture = fixture(upgradeJdbcTemplate);
            upgradeJdbcTemplate.update("INSERT INTO render_output(task_id,attempt_id,storage_path,file_format,file_size,created_at) VALUES (?,?,'attempt-results/legacy/result','EXR',100,now())", fixture[0], fixture[1]);
            Flyway.configure().dataSource(url, username, password).schemas(schema).defaultSchema(schema).load().migrate();
            var output = upgradeJdbcTemplate.queryForMap("SELECT storage_path,storage_backend,file_size FROM render_output");
            assertEquals("attempt-results/legacy/result", output.get("storage_path"));
            assertEquals("DISK", output.get("storage_backend")); assertEquals(100L, output.get("file_size"));
            JdbcTemplate finalJdbcTemplate = upgradeJdbcTemplate;
            assertThrows(DataIntegrityViolationException.class,
                    () -> finalJdbcTemplate.update("UPDATE render_output SET storage_backend='S3'"));
            assertThrows(DataIntegrityViolationException.class,
                    () -> finalJdbcTemplate.update("UPDATE render_output SET storage_path=NULL"));
            assertEquals(0L, upgradeJdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
        } finally { upgradeJdbcTemplate.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"); }
    }

    @Test void persistsEvidenceAndPreservesItOnHoldWithOptimisticConcurrency() {
        ResultTransfer transfer = transfer(fixture(jdbcTemplate));
        transactionTemplate.executeWithoutResult(status -> resultTransferRepository.saveAndFlush(transfer));
        ResultTransfer first = resultTransferRepository.findById(transfer.getId()).orElseThrow();
        ResultTransfer stale = resultTransferRepository.findById(transfer.getId()).orElseThrow();
        first.bindMultipartUpload("fixture-upload", Instant.now());
        first.recordVerification("version-1", "SHA256", "COMPOSITE", "fixture-checksum-2", Instant.now());
        transactionTemplate.executeWithoutResult(status -> resultTransferRepository.saveAndFlush(first));
        stale.hold(Instant.now());
        assertThrows(ObjectOptimisticLockingFailureException.class,
                () -> transactionTemplate.executeWithoutResult(status -> resultTransferRepository.saveAndFlush(stale)));
        ResultTransfer restored = resultTransferRepository.findById(transfer.getId()).orElseThrow();
        assertEquals(ResultTransfer.State.VERIFIED, restored.getState());
        assertEquals("version-1", restored.recordedLocator().orElseThrow().versionId());
        assertEquals("a".repeat(64), restored.getWorkerWholeSha256());
        assertEquals("fixture-checksum-2", restored.getStorageChecksumValue());
        restored.hold(Instant.now());
        transactionTemplate.executeWithoutResult(status -> resultTransferRepository.saveAndFlush(restored));
        ResultTransfer held = resultTransferRepository.findById(transfer.getId()).orElseThrow();
        assertEquals(ResultTransfer.State.HELD, held.getState()); assertEquals("version-1", held.getVersionId());
        assertEquals("fixture-upload", held.getMultipartUploadId());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
    }

    @Test void upgradesV17HeldEvidenceAndEnforcesProofCombinations() {
        String schema = "rg_proof_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        String url = System.getenv("TEST_DB_URL"), username = System.getenv("TEST_DB_USERNAME"), password = System.getenv("TEST_DB_PASSWORD");
        JdbcTemplate isolated = new JdbcTemplate(new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, username, password));
        try {
            Flyway.configure().dataSource(url, username, password).schemas(schema).defaultSchema(schema).target("17").load().migrate();
            long[] owner = fixture(isolated);
            UUID id = UUID.randomUUID();
            isolated.update("""
                    INSERT INTO result_transfer(id,task_id,attempt_id,execution_round,input_fingerprint,purpose,bucket,object_key,
                        expected_size,file_format,worker_whole_sha256,version_id,storage_checksum_algorithm,
                        storage_checksum_type,storage_checksum_value,state,created_at,updated_at)
                    VALUES (?,?,?,1,?,'NORMAL','test',?,100,'PNG',?,'v1','SHA256','FULL_OBJECT','legacy','HELD',now(),now())
                    """, id, owner[0], owner[1], "b".repeat(64), id.toString(), "a".repeat(64));
            Flyway.configure().dataSource(url, username, password).schemas(schema).defaultSchema(schema).load().migrate();
            var row = isolated.queryForMap("SELECT state,verification_proof,storage_checksum_type FROM result_transfer WHERE id=?", id);
            assertEquals("HELD", row.get("state")); assertEquals("STORAGE_CHECKSUM", row.get("verification_proof"));
            assertEquals("FULL_OBJECT", row.get("storage_checksum_type"));
            assertThrows(DataIntegrityViolationException.class, () -> isolated.update("UPDATE result_transfer SET verification_proof='AUTHORIZED_SINGLE_PUT',storage_checksum_type=NULL WHERE id=?", id));
            assertThrows(DataIntegrityViolationException.class, () -> isolated.update("UPDATE result_transfer SET verification_proof=NULL WHERE id=?", id));
        } finally { isolated.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"); }
    }

    @Test void verifiedRetriesAndRejectedEvidenceDoNotDirtyPersistedRow() {
        ResultTransfer transfer = transfer(fixture(jdbcTemplate));
        Instant verifiedAt = Instant.parse("2026-11-27T00:00:00Z");
        transfer.recordVerification("version-stable", "SHA256", "COMPOSITE", "checksum-stable", verifiedAt);
        transactionTemplate.executeWithoutResult(status -> resultTransferRepository.saveAndFlush(transfer));
        long originalRowVersion = resultTransferRepository.findById(transfer.getId()).orElseThrow().getRowVersion();
        transactionTemplate.executeWithoutResult(status -> {
            ResultTransfer managed = resultTransferRepository.findById(transfer.getId()).orElseThrow();
            managed.recordVerification("version-stable", "SHA256", "COMPOSITE", "checksum-stable", verifiedAt.plusSeconds(1));
            for (String invalidVersion : new String[]{null, "", " ", "null", "different"}) {
                assertThrows(IllegalStateException.class, () -> managed.recordVerification(invalidVersion,
                        "SHA256", "COMPOSITE", "checksum-stable", verifiedAt.plusSeconds(2)));
            }
            assertThrows(IllegalStateException.class, () -> managed.recordVerification("version-stable",
                    "SHA256", "COMPOSITE", "different", verifiedAt.plusSeconds(2)));
            resultTransferRepository.flush();
        });
        ResultTransfer restored = resultTransferRepository.findById(transfer.getId()).orElseThrow();
        assertEquals(ResultTransfer.State.VERIFIED, restored.getState());
        assertEquals("version-stable", restored.getVersionId());
        assertEquals("SHA256", restored.getStorageChecksumAlgorithm());
        assertEquals("COMPOSITE", restored.getStorageChecksumType());
        assertEquals("checksum-stable", restored.getStorageChecksumValue());
        assertEquals(verifiedAt, restored.getUpdatedAt());
        assertEquals(originalRowVersion, restored.getRowVersion());
    }

    @Test void databaseRejectsCrossTaskReferenceDeletionAndIncompleteVerification() {
        long[] owner = fixture(jdbcTemplate); long[] other = fixture(jdbcTemplate);
        ResultTransfer transfer = transfer(owner);
        transactionTemplate.executeWithoutResult(status -> resultTransferRepository.saveAndFlush(transfer));
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbcTemplate.update("UPDATE result_transfer SET task_id=? WHERE id=?", other[0], transfer.getId()));
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbcTemplate.update("DELETE FROM task_attempt WHERE id=?", owner[1]));
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbcTemplate.update("UPDATE result_transfer SET state='VERIFIED' WHERE id=?", transfer.getId()));
        assertThrows(DataIntegrityViolationException.class,
                () -> jdbcTemplate.update("UPDATE result_transfer SET version_id='null' WHERE id=?", transfer.getId()));
        assertEquals(ResultTransfer.State.ISSUED, resultTransferRepository.findById(transfer.getId()).orElseThrow().getState());
    }

    private static ResultTransfer transfer(long[] owner) {
        return new ResultTransfer(UUID.randomUUID(), owner[0], owner[1], 1, "b".repeat(64),
                ResultTransfer.Purpose.NORMAL, "fixture-bucket", "attempt/" + owner[1] + "/" + UUID.randomUUID(),
                100, "EXR", "a".repeat(64), Instant.now());
    }
    private static long[] fixture(JdbcTemplate jdbcTemplate) {
        long projectId = jdbcTemplate.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES ('fixture','unused',now()) RETURNING id", Long.class);
        long jobId = jdbcTemplate.queryForObject("INSERT INTO job(project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES (?,'main.blend','Scene',1,1,'PENDING',now()) RETURNING id", Long.class, projectId);
        long workerId = jdbcTemplate.queryForObject("INSERT INTO worker(name,status,created_at) VALUES ('fixture','IDLE',now()) RETURNING id", Long.class);
        long taskId = jdbcTemplate.queryForObject("INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES (?,1,'PENDING',1,0,now(),now()) RETURNING id", Long.class, jobId);
        long attemptId = jdbcTemplate.queryForObject("INSERT INTO task_attempt(task_id,worker_id,execution_round,attempt_number,status,lease_expires_at,assigned_at) VALUES (?,?,1,1,'FAILED',now(),now()) RETURNING id", Long.class, taskId, workerId);
        return new long[]{taskId, attemptId};
    }
}
