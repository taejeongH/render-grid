package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutResponse;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.worker.dto.HeartbeatRequest;
import io.rendergrid.server.domain.worker.dto.RegisterWorkerRequest;
import io.rendergrid.server.domain.worker.service.WorkerService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.regex.Pattern;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import java.security.MessageDigest;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("postgres")
class ResultTransferPutIntegrationTest {
    private static final String SCHEMA = "rg_put_" + UUID.randomUUID().toString().replace("-", "");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static ConfigurableApplicationContext context;
    private static JdbcTemplate jdbcTemplate;
    private static S3Client fixtureClient;
    private static S3PutGateway gateway;
    private static String base;
    private static byte[] png;
    private static String sha;
    private static final Map<String, Object> OBSERVED = new LinkedHashMap<>();
    private ClaimTaskResponse claim;
    private long workerId;
    private long jobId;

    @Configuration(proxyBeanMethods = false)
    @Profile("put-authorization-test")
    static class GatewayConfiguration {
        @Bean @Primary S3PutGateway observedGateway(S3PutProperties properties) { return spy(new S3PutGateway(properties)); }
    }

    @BeforeAll static void start() throws Exception {
        String endpoint = System.getenv("TEST_S3_ENDPOINT"), access = System.getenv("TEST_S3_ACCESS_KEY"), secret = System.getenv("TEST_S3_SECRET_KEY");
        assertNotNull(endpoint, "전용 S3 endpoint가 필요합니다.");
        fixtureClient = S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret))).build();
        String bucket = System.getenv("TEST_S3_BUCKET");
        fixtureClient.createBucket(b -> b.bucket(bucket));
        fixtureClient.putBucketVersioning(b -> b.bucket(bucket).versioningConfiguration(v -> v.status(BucketVersioningStatus.ENABLED)));
        var directory = Files.createTempDirectory("rendergrid-put-authorization-");
        var output = new ByteArrayOutputStream(); ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", output);
        png = output.toByteArray(); sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png));
        context = new SpringApplicationBuilder(ServerApplication.class, GatewayConfiguration.class)
                .profiles("s3-direct-test", "put-authorization-test").web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("put-test", Map.ofEntries(
                        Map.entry("server.address", "127.0.0.1"), Map.entry("server.port", "0"),
                        Map.entry("rendergrid.worker.api-token", "temporary-internal-token"), Map.entry("rendergrid.worker.detection-enabled", "false"),
                        Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")), Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                        Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                        Map.entry("spring.datasource.hikari.schema", SCHEMA), Map.entry("spring.flyway.default-schema", SCHEMA),
                        Map.entry("spring.jpa.properties.hibernate.default_schema", SCHEMA),
                        Map.entry("rendergrid.projects-directory", directory.resolve("projects").toString()),
                        Map.entry("rendergrid.outputs-directory", directory.resolve("outputs").toString()), Map.entry("rendergrid.analysis-directory", directory.resolve("analysis").toString()),
                        Map.entry("rendergrid.s3-put.test-enabled", "true"), Map.entry("rendergrid.s3-put.endpoint", endpoint),
                        Map.entry("rendergrid.s3-put.region", "us-east-1"), Map.entry("rendergrid.s3-put.bucket", bucket),
                        Map.entry("rendergrid.s3-put.access-key", access), Map.entry("rendergrid.s3-put.secret-key", secret),
                        Map.entry("rendergrid.s3-put.url-ttl", "30s"), Map.entry("rendergrid.s3-put.max-file-size", "1024")
                )))).run();
        jdbcTemplate = context.getBean(JdbcTemplate.class); gateway = context.getBean(S3PutGateway.class);
        base = "http://127.0.0.1:" + ((WebServerApplicationContext)context).getWebServer().getPort();
    }
    @AfterAll static void stop() {
        try {
            if (System.getenv("TEST_PUT_EVIDENCE") != null) Files.writeString(Path.of(System.getenv("TEST_PUT_EVIDENCE")), MAPPER.writeValueAsString(OBSERVED));
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
        finally { stopResources(); }
    }
    private static void stopResources() {
        try { if (context != null) { try { jdbcTemplate.execute("DROP SCHEMA " + SCHEMA + " CASCADE"); } finally { context.close(); } } }
        finally { if (fixtureClient != null) fixtureClient.close(); }
    }
    @BeforeEach void fixture() {
        reset(gateway);
        doAnswer(invocation -> { assertFalse(TransactionSynchronizationManager.isActualTransactionActive()); return invocation.callRealMethod(); }).when(gateway).requireVersioning();
        jdbcTemplate.execute("TRUNCATE held_result_transfer,job_deletion_file,project_deletion_file,render_output,task_attempt,task,job,project,worker CASCADE");
        long projectId = jdbcTemplate.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES ('fixture','unused/archive.zip',now()) RETURNING id", Long.class);
        jobId = jdbcTemplate.queryForObject("INSERT INTO job(project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES (?,'main.blend','Scene',1,1,'PENDING',now()) RETURNING id", Long.class, projectId);
        jdbcTemplate.update("INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES (?,1,'PENDING',1,0,now(),now())", jobId);
        var workerService = context.getBean(WorkerService.class);
        workerId = workerService.register(new RegisterWorkerRequest("fixture", 1, 1024L));
        workerService.heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        claim = context.getBean(TaskAssignmentService.class).claim(workerId).orElseThrow();
        context.getBean(TaskAssignmentService.class).start(claim.attemptId(), workerId);
    }
    private ResultTransferPutRequest request(ResultTransfer.Purpose purpose) {
        return new ResultTransferPutRequest(purpose, claim.inputFingerprint(), claim.executionRound(), "PNG", png.length, sha);
    }
    private HttpResponse<String> post(ResultTransferPutRequest request, UUID transferId, Long worker, String secret) throws Exception {
        String path = "/api/v1/internal/attempts/" + claim.attemptId() + "/result-transfers" + (transferId == null ? "" : "/"+transferId+"/put-url");
        var builder = HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer temporary-internal-token").header("Content-Type", "application/json");
        if (worker != null) builder.header("X-Worker-Id", worker.toString());
        if (secret != null) builder.header("X-Recovery-Secret", secret);
        return HTTP.send(builder.POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(request))).build(), HttpResponse.BodyHandlers.ofString());
    }
    private ResultTransferPutResponse authorized(ResultTransfer.Purpose purpose) throws Exception {
        var response = post(request(purpose), null, workerId, claim.recoverySecret());
        assertEquals(200, response.statusCode(), "정상 허가 응답이어야 합니다.");
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        return MAPPER.readValue(response.body(), ResultTransferPutResponse.class);
    }
    @Test void normalPutHasDurableBindingAndReusesSameTransferWithoutCompletion() throws Exception {
        var response = authorized(ResultTransfer.Purpose.NORMAL);
        var repeated = authorized(ResultTransfer.Purpose.NORMAL);
        assertEquals(response.transferId(), repeated.transferId());
        var reissued = post(request(ResultTransfer.Purpose.NORMAL), response.transferId(), workerId, null);
        assertEquals(200, reissued.statusCode());
        var put = HttpRequest.newBuilder(response.uploadUrl()).timeout(Duration.ofSeconds(10));
        response.requiredHeaders().forEach((name, values) -> {
            if (!name.equalsIgnoreCase("host") && !name.equalsIgnoreCase("content-length")) values.forEach(value -> put.header(name, value));
        });
        var stored = HTTP.send(put.PUT(HttpRequest.BodyPublishers.ofByteArray(png)).build(), HttpResponse.BodyHandlers.ofString());
        var code = Pattern.compile("<Code>([A-Za-z0-9_-]{1,64})</Code>").matcher(stored.body());
        OBSERVED.put("putDiagnostic", Map.of("httpStatus", stored.statusCode(), "storageErrorCode", code.find() ? code.group(1) : "NONE_OR_UNRECOGNIZED",
                "inputBytes", png.length, "inputSha256", sha));
        assertEquals(200, stored.statusCode());
        var transfer = context.getBean(ResultTransferRepository.class).findById(response.transferId()).orElseThrow();
        assertEquals(ResultTransfer.State.ISSUED, transfer.getState()); assertEquals(ResultTransfer.UploadMode.PUT, transfer.getUploadMode());
        assertNotNull(transfer.getStorageTargetFingerprint()); assertNotNull(transfer.getUploadAuthorizedUntil());
        assertNull(transfer.getVersionId()); assertNull(transfer.getStorageChecksumValue());
        String uploadedVersion = stored.headers().firstValue("x-amz-version-id").orElseThrow();
        assertFalse(uploadedVersion.isBlank());
        assertArrayEquals(png, fixtureClient.getObjectAsBytes(b -> b.bucket(transfer.getBucket()).key(transfer.getObjectKey()).versionId(uploadedVersion)).asByteArray());
        OBSERVED.put("normalPut", Map.of("httpStatus", stored.statusCode(), "inputBytes", png.length, "inputSha256", sha,
                "responseVersionId", uploadedVersion, "diagnosticVersionGetMatches", true, "transferState", transfer.getState().name(), "productResultConfirmation", false));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
        assertEquals("RUNNING", jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?", String.class, claim.taskId()));
        var cancellation = context.getBean(TaskCancellationService.class);
        cancellation.cancel(jobId); cancellation.confirm(claim.attemptId(), workerId);
        context.getBean(JobDeletionService.class).delete(jobId);
        var retained = jdbcTemplate.queryForMap("SELECT source_snapshot->>'upload_mode' AS mode, source_snapshot->>'storage_target_fingerprint' AS target, source_snapshot->>'upload_authorized_until' AS expires FROM held_result_transfer WHERE transfer_id=?", response.transferId());
        assertEquals("PUT", retained.get("mode")); assertEquals(transfer.getStorageTargetFingerprint(), retained.get("target"));
        assertNotNull(retained.get("expires"));
        OBSERVED.put("heldHandoffPreservesAuthorization", true);

    }
    @Test void candidateRequiresOriginalCredentialAndPhysicalStop() throws Exception {
        jdbcTemplate.update("UPDATE task_attempt SET status='EXPIRED',lease_expires_at=now()-interval '1 second' WHERE id=?", claim.attemptId());
        jdbcTemplate.update("UPDATE task SET status='PENDING' WHERE id=?", claim.taskId());
        assertEquals(409, post(request(ResultTransfer.Purpose.CANDIDATE), null, null, claim.recoverySecret()).statusCode());
        context.getBean(ResultCandidateService.class).confirmStopped(claim.attemptId(), claim.recoverySecret());
        assertEquals(409, post(request(ResultTransfer.Purpose.CANDIDATE), null, null, "wrong").statusCode());
        var response = authorized(ResultTransfer.Purpose.CANDIDATE);
        assertEquals(ResultTransfer.Purpose.CANDIDATE, context.getBean(ResultTransferRepository.class).findById(response.transferId()).orElseThrow().getPurpose());
        assertEquals("EXPIRED", jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?", String.class, claim.attemptId()));
    }
    @Test void rejectsWrongWorkerRoundFingerprintAndExpiredLease() throws Exception {
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), null, workerId+1, null).statusCode());
        var badRound = new ResultTransferPutRequest(ResultTransfer.Purpose.NORMAL, claim.inputFingerprint(), 2, "PNG", png.length, sha);
        assertEquals(409, post(badRound, null, workerId, null).statusCode());
        var badInput = new ResultTransferPutRequest(ResultTransfer.Purpose.NORMAL, "c".repeat(64), 1, "PNG", png.length, sha);
        assertEquals(409, post(badInput, null, workerId, null).statusCode());
        jdbcTemplate.update("UPDATE task_attempt SET lease_expires_at=now()-interval '1 second' WHERE id=?", claim.attemptId());
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
    }
    @ParameterizedTest @ValueSource(strings = {"HELD", "VERIFIED"})
    void reissueDoesNotReopenUncertainOrRecordedEvidence(String state) throws Exception {
        var response = authorized(ResultTransfer.Purpose.NORMAL);
        var repository = context.getBean(ResultTransferRepository.class);
        var transfer = repository.findById(response.transferId()).orElseThrow();
        if ("HELD".equals(state)) transfer.hold(Instant.now());
        else transfer.recordVerification("fixture-version", "SHA256", "FULL_OBJECT", "fixture-checksum", Instant.now());
        repository.saveAndFlush(transfer);
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), response.transferId(), workerId, null).statusCode());
        assertEquals(state, repository.findById(response.transferId()).orElseThrow().getState().name());
    }
    @ParameterizedTest @ValueSource(strings = {"cancel", "delete"})
    void rechecksAuthorityAfterExternalStorageCheck(String operation) throws Exception {
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            invocation.callRealMethod();
            var cancellation = context.getBean(TaskCancellationService.class); cancellation.cancel(jobId);
            if ("delete".equals(operation)) { cancellation.confirm(claim.attemptId(), workerId); context.getBean(JobDeletionService.class).delete(jobId); }
            return null;
        }).when(gateway).requireVersioning();
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        verify(gateway, never()).presign(any());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
    }
    @Test void unavailableStorageCreatesNoTransfer() throws Exception {
        doThrow(new BusinessException(OutputErrorCode.RESULT_TRANSFER_UNAVAILABLE)).when(gateway).requireVersioning();
        assertEquals(503, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
    }
    @Test void localFailureRollsBackAndCommitCallbackFailurePreservesTransferForRetry() throws Exception {
        doAnswer(invocation -> { invocation.callRealMethod(); throw new IllegalStateException("검증용 커밋 전 실패"); }).when(gateway).presign(any());
        assertEquals(500, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
        doAnswer(invocation -> {
            var response = invocation.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { throw new IllegalStateException("검증용 커밋 성공 후 응답 실패"); }
            });
            return response;
        }).when(gateway).presign(any());
        assertEquals(500, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        UUID retained = jdbcTemplate.queryForObject("SELECT id FROM result_transfer", UUID.class);
        doCallRealMethod().when(gateway).presign(any());
        assertEquals(retained, authorized(ResultTransfer.Purpose.NORMAL).transferId());
    }
}
