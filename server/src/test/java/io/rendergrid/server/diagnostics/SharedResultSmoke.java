package io.rendergrid.server.diagnostics;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.zip.ZipInputStream;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

/** 단일 owned EXR와 한 Task만 쓰는 실제 HTTP/PG smoke. 실제 Blender/WorkerApplication 실행은 아니다. */
public final class SharedResultSmoke {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final AtomicInteger blockedPuts = new AtomicInteger();
    static final ConcurrentLinkedQueue<Integer> metadataSizes = new ConcurrentLinkedQueue<>();
    static final List<Map<String, Object>> cases = new ArrayList<>();
    static URI base;
    static String token;
    static Path root;

    private SharedResultSmoke() {}

    public static void main(String[] args) throws Exception {
        String run = args[1]; root = Path.of(args[0]).toAbsolutePath().normalize();
        if (!run.matches("[a-f0-9]{32}") || !Files.readString(root.resolve(".issue141-owned")).equals(run)
                || !System.getenv("TEST_DB_URL").matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/rendergrid_issue141_" + run))
            throw new IllegalArgumentException("새 전용 환경 소유권이 다릅니다.");
        token = System.getenv("INTERNAL_API_TOKEN");
        var properties = Map.<String, Object>ofEntries(Map.entry("issue141.enabled", true),
                Map.entry("server.address", "127.0.0.1"), Map.entry("server.port", "0"),
                Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")), Map.entry("spring.datasource.username", "postgres"),
                Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")), Map.entry("rendergrid.worker.api-token", token),
                Map.entry("rendergrid.projects-directory", root.resolve("projects").toString()),
                Map.entry("rendergrid.outputs-directory", root.resolve("shared").toString()),
                Map.entry("rendergrid.analysis-directory", root.resolve("analysis").toString()),
                Map.entry("rendergrid.metadata.queue.enabled", false), Map.entry("rendergrid.projects.deletion-enabled", false));
        try (var context = new SpringApplicationBuilder(ServerApplication.class, Setup.class).web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("issue141-owned", properties))).run()) {
            base = URI.create("http://127.0.0.1:" + ((WebServerApplicationContext) context).getWebServer().getPort());
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            long project = jdbc.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES('fixture','fixture/archive.zip',now()) RETURNING id", Long.class);
            long job = jdbc.queryForObject("INSERT INTO job(project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES(?,'fixture.blend','Scene',1,1,'PENDING',now()) RETURNING id", Long.class, project);
            long taskId = jdbc.queryForObject("INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES(?,1,'PENDING',1,1,now(),now()) RETURNING id", Long.class, job);
            long oldWorker = jdbc.queryForObject("INSERT INTO worker(name,status,created_at) VALUES('old-fixture','OFFLINE',now()) RETURNING id", Long.class);
            String oldSecret = RecoveryCredential.issue();
            String fingerprint = RecoveryCredential.fingerprint(context.getBean(JobRepository.class).findById(job).orElseThrow(), context.getBean(TaskRepository.class).findById(taskId).orElseThrow());
            long oldAttempt = jdbc.queryForObject("""
                    INSERT INTO task_attempt(task_id,worker_id,execution_round,attempt_number,status,lease_expires_at,assigned_at,started_at,finished_at,execution_stopped_at,recovery_secret_hash,input_fingerprint)
                    VALUES(?,?,1,1,'EXPIRED',now()-interval '1 second',now()-interval '10 seconds',now()-interval '9 seconds',now(),now(),?,?) RETURNING id
                    """, Long.class, taskId, oldWorker, RecoveryCredential.hash(oldSecret), fingerprint);
            jdbc.update("UPDATE task SET current_attempt_id=? WHERE id=?", oldAttempt, taskId);

            Class<?> configuration = Class.forName("io.rendergrid.worker.WorkerConfiguration");
            Object config = configuration.getConstructor(String.class, URI.class, Path.class, String.class, String.class, Duration.class)
                    .newInstance("issue141", base, root.resolve("worker"), "unused", token, Duration.ofSeconds(10));
            Object client = Class.forName("io.rendergrid.worker.WorkerApiClient").getConstructor(configuration).newInstance(config);
            try {
                long worker = (Long) invoke(client, "register", new Class<?>[]{Integer.class, Long.class}, 2, 1024L * 1024 * 1024);
                invoke(client, "heartbeat", new Class<?>[]{long.class, List.class, Double.class, Long.class}, worker, List.of(), null, null);
                Object assigned = invoke(client, "claim", new Class<?>[]{long.class}, worker);
                require(assigned != null, "실제 claim이 없습니다.");
                long attempt = (Long) invoke(assigned, "attemptId", new Class<?>[]{});
                String secret = (String) invoke(assigned, "recoverySecret", new Class<?>[]{});
                invoke(client, "start", new Class<?>[]{long.class, long.class}, attempt, worker);
                Class<?> journalType = Class.forName("io.rendergrid.worker.ResultJournal");
                var journalConstructor = journalType.getDeclaredConstructor(Path.class); journalConstructor.setAccessible(true);
                Object journal = journalConstructor.newInstance(root.resolve("worker"));
                Path directory = (Path) invoke(journal, "createDirectory", new Class<?>[]{long.class}, attempt);
                Object entry = invoke(journal, "prepare", new Class<?>[]{assigned.getClass(), long.class, Path.class}, assigned, worker, directory);
                Path local = directory.resolve("output/result.exr"); Files.createDirectory(local.getParent());
                Files.copy(root.resolve("fixture.exr"), local);
                try (FileChannel file = FileChannel.open(local, StandardOpenOption.WRITE)) { file.force(true); }
                entry = invoke(journal, "ready", new Class<?>[]{entry.getClass(), String.class}, entry, "EXR");
                invoke(journal, "verify", new Class<?>[]{entry.getClass()}, entry);
                invoke(client, "stopped", new Class<?>[]{entry.getClass()}, entry);
                String sha = SharedResultAdapter.sha(local);
                var result = new ResultCandidateRequest(fingerprint, 1, "EXR", Files.size(local), sha);
                var prepared = rpc(attempt, "prepare", secret, new SharedResultAdapter.Notice(worker, null, result), 200);
                String readyKey = prepared.get("relativeReadyKey").stringValue();
                Path part = root.resolve("shared").resolve(prepared.get("relativePartKey").stringValue());
                Path ready = root.resolve("shared").resolve(readyKey);
                long copyStart = System.nanoTime(), copied = 0;
                double forceMs;
                try (InputStream input = Files.newInputStream(local); FileChannel output = FileChannel.open(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    byte[] buffer = new byte[65536];
                    for (int n; (n = input.read(buffer)) != -1;) {
                        ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, n); while (bytes.hasRemaining()) output.write(bytes); copied += n;
                    }
                    long forceStart = System.nanoTime(); output.force(true); forceMs = (System.nanoTime() - forceStart) / 1e6;
                }
                double copyWithForceMs = (System.nanoTime() - copyStart) / 1e6;
                long readyStart = System.nanoTime();
                Files.move(part, ready, StandardCopyOption.ATOMIC_MOVE);
                double readyPublishMs = (System.nanoTime() - readyStart) / 1e6;
                require(copied == result.fileSize() && sha.equals(SharedResultAdapter.sha(ready)), "공유 복사 바이트가 다릅니다.");
                require(Files.exists(local) && Files.exists(directory.resolve("submission.json")), "확정 전 원본/저널이 없습니다.");

                rpc(attempt, "finish", secret, new SharedResultAdapter.Notice(worker, "../../elsewhere", result), 400);
                rpc(attempt, "finish", secret, new SharedResultAdapter.Notice(worker, readyKey,
                        new ResultCandidateRequest(fingerprint, 1, "EXR", result.fileSize() + 1, sha)), 409);
                rpc(attempt, "finish", secret, new SharedResultAdapter.Notice(worker, readyKey,
                        new ResultCandidateRequest(fingerprint, 1, "EXR", result.fileSize(), "0".repeat(64))), 409);
                rpc(attempt, "finish", secret, new SharedResultAdapter.Notice(worker, readyKey,
                        new ResultCandidateRequest(fingerprint, 1, "PNG", result.fileSize(), sha)), 409);
                rpc(attempt, "finish", "a".repeat(43), new SharedResultAdapter.Notice(worker, readyKey, result), 409);
                require(jdbc.queryForObject("SELECT count(*) FROM render_output", Long.class) == 0, "잘못된 요청이 결과를 확정했습니다.");
                var accepted = rpc(attempt, "finish", secret, new SharedResultAdapter.Notice(worker, readyKey, result), 200);
                require("ACCEPTED".equals(accepted.get("status").stringValue()), "기존 complete가 성공하지 않았습니다.");
                require("ACCEPTED".equals(rpc(attempt, "finish", secret, new SharedResultAdapter.Notice(worker, readyKey, result), 200).get("status").stringValue()), "중복이 멱등하지 않습니다.");
                require("ALREADY_COMPLETED".equals(rpc(oldAttempt, "prepare", oldSecret, new SharedResultAdapter.Notice(oldWorker, null, result), 200).get("status").stringValue()), "이전 Attempt가 새 성공을 덮었습니다.");
                Map<String, Object> confirmed = jdbc.queryForMap("SELECT attempt_id,storage_path FROM render_output WHERE task_id=?", taskId);
                Path finalFile = root.resolve("shared").resolve(confirmed.get("storage_path").toString());
                require(((Number) confirmed.get("attempt_id")).longValue() == attempt && sha.equals(SharedResultAdapter.sha(finalFile)), "DB 소유권/원본이 다릅니다.");
                require("COMPLETED".equals(jdbc.queryForObject("SELECT status FROM task WHERE id=?", String.class, taskId)), "Task가 완료되지 않았습니다.");
                require(jdbc.queryForObject("SELECT current_attempt_id FROM task WHERE id=?", Long.class, taskId) == attempt, "현재 Attempt 참조가 다릅니다.");
                require("EXPIRED".equals(jdbc.queryForObject("SELECT status FROM task_attempt WHERE id=?", String.class, oldAttempt)), "과거 권한이 부활했습니다.");
                invoke(journal, "verify", new Class<?>[]{entry.getClass()}, entry);
                try (HttpClient download = HttpClient.newHttpClient()) {
                    var response = download.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/" + job + "/outputs/1/download")).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                    require(response.statusCode() == 200 && sha.equals(HttpResultTransferProbe.hash(response.body())), "개별 다운로드 바이트가 다릅니다.");
                    var zipped = download.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/" + job + "/outputs/download")).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                    try (ZipInputStream zip = new ZipInputStream(zipped.body())) {
                        require(zipped.statusCode() == 200 && zip.getNextEntry() != null && sha.equals(HttpResultTransferProbe.hashWithoutClose(zip)) && zip.getNextEntry() == null, "ZIP 바이트가 다릅니다.");
                    }
                }
                require(blockedPuts.get() == 0, "파일 본문 PUT이 시도됐습니다.");
                long outputCount = jdbc.queryForObject("SELECT count(*) FROM render_output", Long.class);
                require(outputCount == 1, "결과 개수가 다릅니다.");
                Files.writeString(root.resolve("smoke-evidence.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.ofEntries(
                        Map.entry("status", "PASS_TRUSTED_LOCAL_DIRECTORY_ONLY"), Map.entry("inputBytes", copied), Map.entry("sha256", sha),
                        Map.entry("copyIncludingForceMs", copyWithForceMs), Map.entry("forceMs", forceMs),
                        Map.entry("readyPublishMs", readyPublishMs),
                        Map.entry("largeHttpPutAttempts", blockedPuts.get()), Map.entry("metadataBodyBytes", metadataSizes),
                        Map.entry("httpCases", cases), Map.entry("serverPhases", context.getBean(SharedResultAdapter.class).observations),
                        Map.entry("sourceJournalAndOutputRetainedAfterConfirmation", true), Map.entry("databaseOutputCount", outputCount),
                        Map.entry("currentAttemptOwnsOutput", true), Map.entry("oldAttemptDisposition", "ALREADY_COMPLETED"))));
            } finally { invoke(client, "close", new Class<?>[]{}); }
        }
    }

    static Object invoke(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        try { Method method = target.getClass().getDeclaredMethod(name, types); method.setAccessible(true); return method.invoke(target, args); }
        catch (InvocationTargetException failure) { if (failure.getCause() instanceof Exception cause) throw cause; throw failure; }
    }

    static JsonNode rpc(long attempt, String action, String secret, SharedResultAdapter.Notice notice, int expected) throws Exception {
        String body = JSON.writeValueAsString(notice);
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/internal/test/shared/" + attempt + "/" + action))
                    .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token).header("X-Recovery-Secret", secret)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            cases.add(Map.of("action", action, "expectedHttp", expected, "actualHttp", response.statusCode()));
            require(response.statusCode() == expected, "메타 통지 응답이 다릅니다: " + action + ": " + response.statusCode());
            return JSON.readTree(response.body());
        }
    }
    static void require(boolean value, String message) { if (!value) throw new IllegalStateException(message); }

    @TestConfiguration(proxyBeanMethods = false)
    static class Setup {
        @Bean SharedResultAdapter sharedAdapter(RenderGridProperties properties, ResultCandidateService candidateService,
                OutputStorage outputStorage, OutputService outputService, PlatformTransactionManager manager) {
            return new SharedResultAdapter(properties.outputsDirectory(), candidateService, outputStorage, outputService, manager);
        }
        @Bean FilterRegistrationBean<Filter> noFilePut() {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>((request, response, chain) -> {
                HttpServletRequest http = (HttpServletRequest) request;
                if ("PUT".equals(http.getMethod()) && http.getRequestURI().matches("/api/v1/internal/attempts/[0-9]+/(candidate/)?output")) {
                    blockedPuts.incrementAndGet(); ((HttpServletResponse) response).setStatus(405); return;
                }
                chain.doFilter(request, response);
            });
            registration.addUrlPatterns("/api/v1/internal/*"); return registration;
        }
    }

    @RestController
    @ConditionalOnProperty(name = "issue141.enabled", havingValue = "true")
    static class MetadataController {
        private final SharedResultAdapter sharedResultAdapter;
        MetadataController(SharedResultAdapter sharedResultAdapter) { this.sharedResultAdapter = sharedResultAdapter; }
        @PostMapping("/api/v1/internal/test/shared/{attempt}/{action}")
        public ResponseEntity<?> notify(@PathVariable("attempt") long attempt, @PathVariable("action") String action,
                @RequestHeader("X-Recovery-Secret") String secret, HttpServletRequest request) throws Exception {
            byte[] bytes = request.getInputStream().readNBytes(4097);
            metadataSizes.add(bytes.length);
            if (bytes.length > 4096) return ResponseEntity.status(413).body(Map.of("status", "POC_METADATA_TOO_LARGE"));
            SharedResultAdapter.Notice notice = JSON.readValue(bytes, SharedResultAdapter.Notice.class);
            if ("prepare".equals(action)) return ResponseEntity.ok(sharedResultAdapter.prepare(attempt, secret, notice));
            if ("finish".equals(action)) return ResponseEntity.ok(Map.of("status", sharedResultAdapter.finish(attempt, secret, notice)));
            return ResponseEntity.notFound().build();
        }
    }
}
