package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.controller.OutputQueryController;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class OutputQueryIntegrationTest {
    private static final String SCHEMA = "rg_output_" + UUID.randomUUID().toString().replace("-", "");
    private static ConfigurableApplicationContext context;
    private static Path directory;

    @BeforeAll static void start() throws Exception {
        directory = Files.createTempDirectory("rendergrid-output-query-");
        context = new SpringApplicationBuilder(ServerApplication.class).web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("output-test", Map.ofEntries(
                        Map.entry("rendergrid.worker.api-token", "test-token"),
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
    }

    @AfterAll static void stop() {
        if (context != null) {
            try { context.getBean(JdbcTemplate.class).execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }
            finally { context.close(); }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"PARTIALLY_COMPLETED", "CANCELLED", "RUNNING"})
    void exposesOnlyRegisteredOutputsRegardlessOfJobStatus(String status) throws Exception {
        JdbcTemplate jdbcTemplate = context.getBean(JdbcTemplate.class);
        long projectId = jdbcTemplate.queryForObject("""
                INSERT INTO project(name, archive_path, created_at) VALUES ('fixture', 'unused', now()) RETURNING id
                """, Long.class);
        long jobId = jdbcTemplate.queryForObject("""
                INSERT INTO job(project_id, blend_file_path, scene_name, start_frame, end_frame, status, created_at)
                VALUES (?, 'scene.blend', 'Scene', -1, 1, ?, now()) RETURNING id
                """, Long.class, projectId, status);
        long workerId = jdbcTemplate.queryForObject("""
                INSERT INTO worker(name, status, created_at) VALUES ('fixture', 'IDLE', now()) RETURNING id
                """, Long.class);
        byte[] original = new byte[]{118, 47, 49, 1, 8, (byte) status.hashCode()};
        for (int frame = -1; frame <= 1; frame++) {
            long taskId = jdbcTemplate.queryForObject("""
                    INSERT INTO task(job_id, frame_number, status, execution_round, retry_count, created_at, updated_at)
                    VALUES (?, ?, ?, 1, 0, now(), now()) RETURNING id
                    """, Long.class, jobId, frame, frame == 0 ? "COMPLETED" : switch (status) {
                        case "CANCELLED" -> "CANCELLED";
                        case "RUNNING" -> "PENDING";
                        default -> "FAILED";
                    });
            long attemptId = jdbcTemplate.queryForObject("""
                    INSERT INTO task_attempt(task_id, worker_id, execution_round, attempt_number, status, lease_expires_at, assigned_at)
                    VALUES (?, ?, 1, 1, ?, now(), now()) RETURNING id
                    """, Long.class, taskId, workerId, frame == 0 ? "COMPLETED" : "FAILED");
            jdbcTemplate.update("UPDATE task SET current_attempt_id = ? WHERE id = ?", attemptId, taskId);
            String storagePath = "attempt-results/" + attemptId + "/result";
            Path file = directory.resolve("outputs").resolve(storagePath);
            Files.createDirectories(file.getParent());
            Files.write(file, original);
            // 다른 프레임의 실패·미확정 파일도 디스크에 두어 DB 등록만 공개 기준임을 검증한다.
            if (frame == 0) jdbcTemplate.update("""
                    INSERT INTO render_output(task_id, attempt_id, storage_path, file_format, file_size, created_at)
                    VALUES (?, ?, ?, 'EXR', ?, now())
                    """, taskId, attemptId, storagePath, original.length);
        }
        OutputQueryService outputQueryService = context.getBean(OutputQueryService.class);
        assertEquals(1, outputQueryService.list(jobId).size());
        assertEquals(0, outputQueryService.get(jobId, 0).frameNumber());
        assertEquals("OUTPUT_NOT_FOUND", assertThrows(BusinessException.class,
                () -> outputQueryService.get(jobId, 1)).getErrorCode().getCode());
        OutputQueryController outputQueryController = context.getBean(OutputQueryController.class);
        try (var input = outputQueryController.download(jobId, 0).getBody().getInputStream()) {
            assertArrayEquals(original, input.readAllBytes());
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        outputQueryController.downloadZip(jobId, response);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            assertEquals("frame-0.exr", zip.getNextEntry().getName());
            assertArrayEquals(original, zip.readAllBytes());
            assertNull(zip.getNextEntry());
        }

        // 기존 INSERT는 NULL을 유지하며 접두사 조회는 같은 결과 projection으로 처리한다.
        jdbcTemplate.update("UPDATE job SET output_prefix = 'EJD_001' WHERE id = ?", jobId);
        assertEquals("EJD_001.0000.exr", outputQueryService.get(jobId, 0).fileName());
        assertEquals("EJD_001", outputQueryService.list(jobId).getFirst().outputPrefix());
        assertEquals("attachment; filename=\"EJD_001.0000.exr\"", outputQueryController.download(jobId, 0).getHeaders().getFirst("Content-Disposition"));
        MockHttpServletResponse named = new MockHttpServletResponse(); outputQueryController.downloadZip(jobId, named);
        try (var zip = new ZipInputStream(new ByteArrayInputStream(named.getContentAsByteArray()))) {
            assertEquals("EJD_001.0000.exr", zip.getNextEntry().getName()); assertArrayEquals(original, zip.readAllBytes());
        }

        // 같은 접두사를 사용하는 다른 Job의 원본도 각 Attempt 경로에 남아 있어야 한다.
        for (var row : jdbcTemplate.queryForList("SELECT o.storage_path, j.status FROM render_output o JOIN task t ON t.id=o.task_id JOIN job j ON j.id=t.job_id WHERE j.output_prefix='EJD_001'")) {
            byte[] expected = new byte[]{118, 47, 49, 1, 8, (byte) row.get("status").toString().hashCode()};
            assertArrayEquals(expected, Files.readAllBytes(directory.resolve("outputs").resolve(row.get("storage_path").toString())));
        }
        assertEquals(status, jdbcTemplate.queryForObject("SELECT status FROM job WHERE id = ?", String.class, jobId));
    }
}
