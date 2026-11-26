package io.rendergrid.server.diagnostics;

import com.sun.management.OperatingSystemMXBean;
import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.zip.ZipInputStream;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** 실제 HTTP/DB를 사용하되 Blender 실행 대신 전용 DB fixture와 기존 소유 입력을 쓰는 유한 probe. */
public final class HttpResultTransferProbe {
    static final ConcurrentLinkedQueue<Map<String, Object>> METRICS = new ConcurrentLinkedQueue<>();
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final OperatingSystemMXBean OS = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    static volatile String group = "startup";
    static Path root;
    static ConfigurableApplicationContext context;
    static JdbcTemplate jdbc;
    static URI base;
    static String token;
    static long projectId;
    static long expires;

    private HttpResultTransferProbe() {}

    public static void main(String[] args) throws Exception {
        String run = args[1]; root = Path.of(args[0]).toAbsolutePath().normalize();
        if (!run.matches("[a-f0-9]{32}") || !Files.readString(root.resolve(".issue134-http-owned")).equals(run)
                || !System.getenv("TEST_DB_URL").matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/rendergrid_issue134_" + run))
            throw new IllegalArgumentException("새 전용 환경 소유권이 일치하지 않습니다.");
        token = System.getenv("INTERNAL_API_TOKEN");
        expires = System.nanoTime() + 300_000_000_000L;
        var properties = Map.<String, Object>ofEntries(
                Map.entry("server.address", "127.0.0.1"), Map.entry("server.port", "0"),
                Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")),
                Map.entry("spring.datasource.username", "postgres"), Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                Map.entry("rendergrid.worker.api-token", token), Map.entry("rendergrid.projects-directory", root.resolve("projects").toString()),
                Map.entry("rendergrid.outputs-directory", root.resolve("outputs").toString()),
                Map.entry("rendergrid.analysis-directory", root.resolve("analysis").toString()),
                Map.entry("rendergrid.metadata.queue.enabled", false), Map.entry("rendergrid.projects.deletion-enabled", false));
        try {
            context = new SpringApplicationBuilder(ServerApplication.class, Instrumentation.class).web(WebApplicationType.SERVLET)
                    .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("issue134-owned", properties))).run();
            jdbc = context.getBean(JdbcTemplate.class);
            base = URI.create("http://127.0.0.1:" + ((WebServerApplicationContext) context).getWebServer().getPort());
            projectId = jdbc.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES('fixture','fixture/archive.zip',now()) RETURNING id", Long.class);
            for (String input : List.of("small.png", "small.exr", "medium.png", "medium.exr")) {
                for (int round = 1; round <= 3; round++) {
                    group = input + "/round" + round;
                    normal(input); candidate(input);
                }
            }
            group = "medium.exr/concurrency2";
            // 두 Worker와 두 독립 Job이다. 동일 Job Lock 경합 실험과 혼동하지 않는다.
            try (var executor = Executors.newFixedThreadPool(2)) {
                for (var future : executor.invokeAll(List.of((Callable<Void>) () -> { normal("medium.exr"); return null; },
                        (Callable<Void>) () -> { normal("medium.exr"); return null; }))) future.get();
            }
            group = "pending-cancel";
            long cancelledJob = pending();
            request("/api/v1/jobs/" + cancelledJob + "/cancel", "{}", 202);
            require("CANCELLED".equals(jdbc.queryForObject("SELECT status FROM job WHERE id=?", String.class, cancelledJob)), "취소 상태가 다릅니다.");
            Map<String, Object> result = Map.of("scope", "REAL_HTTP_PG_WORKER_CLIENT_WITH_DATABASE_FIXTURE",
                    "rows", new ArrayList<>(METRICS), "outputCount", jdbc.queryForObject("SELECT count(*) FROM render_output", Long.class),
                    "fileAndDatabaseOwnershipChecked", true, "lockWaitAndHoldMeasured", false,
                    "serverAndClientShareProcess", true, "workerApplicationAndBlenderExecuted", false,
                    "processCpuTotalNanos", OS.getProcessCpuTime());
            Files.writeString(root.resolve("http-evidence.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        } finally { if (context != null) context.close(); }
    }

    static long pending() {
        long job = jdbc.queryForObject("INSERT INTO job(project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES(?,'fixture.blend','Scene',1,1,'PENDING',now()) RETURNING id", Long.class, projectId);
        jdbc.update("INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES(?,1,'PENDING',1,0,now(),now())", job);
        return job;
    }

    static void normal(String name) throws Exception {
        Path input = root.resolve("inputs").resolve(name); String format = name.endsWith("png") ? "PNG" : "EXR";
        try (Worker client = new Worker()) {
            long worker = (Long) client.call("register", new Class<?>[]{Integer.class, Long.class}, 2, 1024L * 1024 * 1024);
            client.heartbeat(worker, List.of());
            long ownJob = pending();
            Object task = client.call("claim", new Class<?>[]{long.class}, worker);
            require(task != null, "실제 claim이 배정되지 않았습니다.");
            long attempt = (Long) task.getClass().getMethod("attemptId").invoke(task);
            long taskId = (Long) task.getClass().getMethod("taskId").invoke(task);
            long actualJob = jdbc.queryForObject("SELECT job_id FROM task WHERE id=?", Long.class, taskId);
            // 동시 claim에서는 두 FIFO Job 중 어느 것을 받아도 유효하며 실제 할당을 기록한다.
            client.call("start", new Class<?>[]{long.class, long.class}, attempt, worker);
            client.heartbeat(worker, List.of(attempt));
            Object entry = entry(task, worker, input, format);
            Class<?> entryType = entry.getClass();
            client.timed("normal_stopped", "stopped", new Class<?>[]{entryType}, entry);
            require("NORMAL".equals(client.timed("normal_check", "candidate", new Class<?>[]{entryType, String.class}, entry, "check")), "정상 제출 사전 심사가 다릅니다.");
            client.timed("put_first", "uploadOutput", new Class<?>[]{long.class, long.class, Path.class}, attempt, worker, input);
            client.timed("put_duplicate", "uploadOutput", new Class<?>[]{long.class, long.class, Path.class}, attempt, worker, input);
            client.heartbeat(worker, List.of(attempt));
            require(client.call("claim", new Class<?>[]{long.class}, worker) == null, "점유 Worker가 추가 배정을 받았습니다.");
            client.timed("complete", "complete", new Class<?>[]{long.class, long.class, String.class}, attempt, worker, format);
            client.timed("complete_duplicate", "complete", new Class<?>[]{long.class, long.class, String.class}, attempt, worker, format);
            verify(attempt, actualJob, input);
            require(ownJob > 0, "fixture Job이 없습니다.");
        }
    }

    static void candidate(String name) throws Exception {
        Path input = root.resolve("inputs").resolve(name); String format = name.endsWith("png") ? "PNG" : "EXR";
        try (Worker client = new Worker()) {
            long worker = (Long) client.call("register", new Class<?>[]{Integer.class, Long.class}, 2, 1024L * 1024 * 1024);
            long job = pending();
            long task = jdbc.queryForObject("SELECT id FROM task WHERE job_id=?", Long.class, job);
            String secret = RecoveryCredential.issue();
            String fingerprint = RecoveryCredential.fingerprint(context.getBean(JobRepository.class).findById(job).orElseThrow(), context.getBean(TaskRepository.class).findById(task).orElseThrow());
            long attempt = jdbc.queryForObject("""
                    INSERT INTO task_attempt(task_id,worker_id,execution_round,attempt_number,status,lease_expires_at,assigned_at,started_at,finished_at,recovery_secret_hash,input_fingerprint)
                    VALUES(?,?,1,1,'EXPIRED',now()-interval '1 second',now()-interval '10 seconds',now()-interval '9 seconds',now(),?,?) RETURNING id
                    """, Long.class, task, worker, RecoveryCredential.hash(secret), fingerprint);
            jdbc.update("UPDATE task SET current_attempt_id=? WHERE id=?", attempt, task);
            Class<?> assigned = Class.forName("io.rendergrid.worker.AssignedTask");
            Object assignment = assigned.getConstructor(long.class, long.class, long.class, String.class, String.class, int.class, String.class, String.class, String.class, String.class, int.class)
                    .newInstance(task, attempt, projectId, "fixture.blend", "Scene", 1, "CYCLES", "CPU", secret, fingerprint, 1);
            Object entry = entry(assignment, worker, input, format);
            Class<?> entryClass = entry.getClass();
            client.timed("candidate_stopped", "stopped", new Class<?>[]{entryClass}, entry);
            require("UPLOAD".equals(client.timed("candidate_check", "candidate", new Class<?>[]{entryClass, String.class}, entry, "check")), "후보 심사가 다릅니다.");
            client.timed("candidate_put", "uploadCandidate", new Class<?>[]{entryClass, Path.class}, entry, input);
            require("ACCEPTED".equals(client.timed("candidate_adopt", "candidate", new Class<?>[]{entryClass, String.class}, entry, "adopt")), "후보 채택이 다릅니다.");
            require("ACCEPTED".equals(client.timed("candidate_adopt_duplicate", "candidate", new Class<?>[]{entryClass, String.class}, entry, "adopt")), "중복 채택이 다릅니다.");
            require("EXPIRED".equals(jdbc.queryForObject("SELECT status FROM task_attempt WHERE id=?", String.class, attempt)), "이전 실행 권한이 부활했습니다.");
            verify(attempt, job, input);
        }
    }

    static Object entry(Object assignment, long worker, Path input, String format) throws Exception {
        Class<?> type = Class.forName("io.rendergrid.worker.ResultJournal$Entry");
        var constructor = type.getDeclaredConstructors()[0]; constructor.setAccessible(true);
        return constructor.newInstance(assignment, worker, "owned-fixture", "PENDING", null, null, format, Files.size(input), hash(Files.newInputStream(input)));
    }

    static void verify(long attempt, long job, Path input) throws Exception {
        String expected = hash(Files.newInputStream(input));
        Map<String, Object> output = jdbc.queryForMap("SELECT attempt_id,storage_path FROM render_output o JOIN task t ON t.id=o.task_id WHERE t.job_id=?", job);
        require(((Number) output.get("attempt_id")).longValue() == attempt, "결과 소유권이 다릅니다.");
        require(expected.equals(hash(Files.newInputStream(root.resolve("outputs").resolve(output.get("storage_path").toString())))), "서버 원본 hash가 다릅니다.");
        try (HttpClient client = HttpClient.newHttpClient()) {
            long begin = System.nanoTime();
            var response = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/" + job + "/outputs/1/download")).GET().timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofInputStream());
            require(response.statusCode() == 200 && expected.equals(hash(response.body())), "개별 다운로드가 다릅니다.");
            metric("http_download", begin, false);
            begin = System.nanoTime();
            var zipped = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/" + job + "/outputs/download")).GET().timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofInputStream());
            try (ZipInputStream zip = new ZipInputStream(zipped.body())) {
                require(zipped.statusCode() == 200 && zip.getNextEntry() != null && expected.equals(hashWithoutClose(zip)) && zip.getNextEntry() == null, "ZIP 다운로드가 다릅니다.");
            }
            metric("http_zip_download", begin, false);
        }
    }

    static void request(String path, String body, int expected) throws Exception {
        long begin = System.nanoTime();
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(base.resolve(path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
            require(response.statusCode() == expected, "검증 요청 응답이 다릅니다.");
        }
        metric("http_pending_cancel", begin, false);
    }

    static void require(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    static String hash(InputStream input) throws Exception { try (input) { return hashWithoutClose(input); } }
    static String hashWithoutClose(InputStream input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[65536];
        for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
        return HexFormat.of().formatHex(digest.digest());
    }
    static void metric(String operation, long start, boolean transaction) {
        METRICS.add(Map.of("group", group, "operation", operation, "elapsedMs", (System.nanoTime() - start) / 1e6,
                "transactionActive", transaction, "processCpuNanosAtEnd", OS.getProcessCpuTime(),
                "heapUsedAtEnd", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed()));
        if (System.nanoTime() > expires) throw new IllegalStateException("HTTP probe 시간 예산 초과입니다.");
    }

    /** 모듈 의존성을 운영 빌드에 추가하지 않고 원래 WorkerApiClient를 측정 클래스패스에서 호출한다. */
    static final class Worker implements AutoCloseable {
        final Object delegate;
        Worker() throws Exception {
            Class<?> configuration = Class.forName("io.rendergrid.worker.WorkerConfiguration");
            Object config = configuration.getConstructor(String.class, URI.class, Path.class, String.class, String.class, Duration.class)
                    .newInstance("issue134-fixture", base, root.resolve("worker"), "unused", token, Duration.ofSeconds(10));
            delegate = Class.forName("io.rendergrid.worker.WorkerApiClient").getConstructor(configuration).newInstance(config);
        }
        Object call(String method, Class<?>[] types, Object... args) throws Exception {
            try { Method target = delegate.getClass().getDeclaredMethod(method, types); target.setAccessible(true); return target.invoke(delegate, args); }
            catch (InvocationTargetException failure) { if (failure.getCause() instanceof Exception cause) throw cause; throw failure; }
        }
        Object timed(String operation, String method, Class<?>[] types, Object... args) throws Exception {
            long begin = System.nanoTime(); Object result = call(method, types, args); metric(operation, begin, false); return result;
        }
        void heartbeat(long worker, List<Long> attempts) throws Exception {
            timed("http_heartbeat", "heartbeat", new Class<?>[]{long.class, List.class, Double.class, Long.class}, worker, attempts, null, null);
        }
        @Override public void close() throws Exception { call("close", new Class<?>[]{}); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Instrumentation {
        @Bean @Primary OutputStorage timedStorage(RenderGridProperties properties, OutputValidator validator) {
            return new OutputStorage(properties, validator) {
                @Override public Path stage(InputStream input) throws IOException {
                    long start = System.nanoTime(); boolean tx = TransactionSynchronizationManager.isActualTransactionActive();
                    Path result = super.stage(input); metric("storage_stage_force", start, tx); return result;
                }
                @Override public String validate(Path file) throws IOException {
                    long start = System.nanoTime(); boolean tx = TransactionSynchronizationManager.isActualTransactionActive();
                    String result = super.validate(file); metric("storage_validate", start, tx); return result;
                }
                @Override public void install(long attempt, Path staged) throws IOException {
                    boolean duplicate = Files.exists(file(attempt)); long start = System.nanoTime();
                    boolean tx = TransactionSynchronizationManager.isActualTransactionActive();
                    super.install(attempt, staged); metric(duplicate ? "storage_mismatch_install" : "storage_atomic_install", start, tx);
                }
            };
        }
    }
}
