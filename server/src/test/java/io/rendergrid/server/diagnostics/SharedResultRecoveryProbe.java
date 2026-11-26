package io.rendergrid.server.diagnostics;

import io.rendergrid.server.ServerApplication;
import com.sun.management.OperatingSystemMXBean;
import jakarta.servlet.Filter;
import java.lang.management.ManagementFactory;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 실제 HTTP/PG와 제한 스트림·latch로 경계를 검증한다. 프로세스 장애나 네트워크 손실과 구분한다. */
public final class SharedResultRecoveryProbe {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final List<Map<String, Object>> evidence = new ArrayList<>();
    static final List<Map<String, Object>> ownershipEvidence = new ArrayList<>();
    static final List<Map<String, String>> confirmed = new ArrayList<>();
    static Path root;
    static String run, token;
    static URI base;
    static ConfigurableApplicationContext context;
    static JdbcTemplate jdbc;
    static volatile Gate gate;

    private SharedResultRecoveryProbe() {}

    public static void main(String[] args) throws Exception {
        root = Path.of(args[0]).toAbsolutePath().normalize(); run = args[1]; token = System.getenv("INTERNAL_API_TOKEN");
        check(run.matches("[a-f0-9]{32}") && Files.readString(root.resolve(".issue143-owned")).equals(run)
                && System.getenv("TEST_DB_URL").matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/rendergrid_issue143_" + run), "전용 환경이 아닙니다.");
        Files.writeString(root.resolve("outside-shared-sentinel"), "untouched");
        png(root.resolve("one.png"), 0xff112233); png(root.resolve("two.png"), 0xffaabbcc);
        try {
            start(); candidate(); partialCopy(); responseLossDouble(); newerWins(); contextRestart(); cancelDuringCopy(); lockCompetition();
            for (var item : confirmed) check(item.get("sha").equals(SharedResultAdapter.sha(Path.of(item.get("path")))), "다른 결과 바이트가 바뀌었습니다.");
            check("untouched".equals(Files.readString(root.resolve("outside-shared-sentinel"))), "공유 루트 밖 파일이 바뀌었습니다.");
            check(SharedResultSmoke.blockedPuts.get() == 0, "큰 HTTP PUT이 시도됐습니다.");
            Files.writeString(root.resolve("recovery-evidence.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                    "scope", "REAL_HTTP_PG_WITH_SQL_FIXTURES_STREAM_FAULT_AND_LATCHES", "cases", evidence,
                    "unintendedDatabaseResults", 0, "otherConfirmedBytesChanged", 0, "outsideSharedDamage", 0,
                    "largeHttpPutAttempts", SharedResultSmoke.blockedPuts.get(), "contextRestartsNotProcessRestarts", 1,
                    "ownershipChecks", ownershipEvidence,
                    "combinedProcessCpuNanos", ((OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime())));
        } finally { if (context != null) context.close(); }
    }

    static void start() {
        var values = Map.<String, Object>ofEntries(Map.entry("issue141.enabled", true), Map.entry("server.port", "0"), Map.entry("server.address", "127.0.0.1"),
                Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")), Map.entry("spring.datasource.username", "postgres"), Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                Map.entry("rendergrid.worker.api-token", token), Map.entry("rendergrid.projects-directory", root.resolve("projects").toString()),
                Map.entry("rendergrid.outputs-directory", root.resolve("shared").toString()), Map.entry("rendergrid.analysis-directory", root.resolve("analysis").toString()),
                Map.entry("rendergrid.metadata.queue.enabled", false), Map.entry("rendergrid.projects.deletion-enabled", false));
        context = new SpringApplicationBuilder(ServerApplication.class, Setup.class).web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("issue143", values))).run();
        jdbc = context.getBean(JdbcTemplate.class);
        base = URI.create("http://127.0.0.1:" + ((WebServerApplicationContext) context).getWebServer().getPort());
    }

    record Pair(long job, long task, long oldAttempt, Object oldAssignment, long oldWorker, long currentAttempt,
                Object currentAssignment, long currentWorker, Object client) implements AutoCloseable {
        @Override public void close() throws Exception { invoke(client, "close", new Class<?>[]{}); }
    }
    record Local(Object journal, Object entry, Object assignment, long worker, Path file, ResultCandidateRequest result) {}
    record Ready(String part, String ready) {}

    static Pair pair() throws Exception {
        long project = jdbc.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES('fixture','fixture/archive.zip',now()) RETURNING id", Long.class);
        long job = jdbc.queryForObject("INSERT INTO job(project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES(?,'fixture.blend','Scene',1,1,'PENDING',now()) RETURNING id", Long.class, project);
        long task = jdbc.queryForObject("INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES(?,1,'PENDING',1,1,now(),now()) RETURNING id", Long.class, job);
        long oldWorker = jdbc.queryForObject("INSERT INTO worker(name,status,created_at) VALUES('old-fixture','OFFLINE',now()) RETURNING id", Long.class);
        String secret = RecoveryCredential.issue();
        String fingerprint = RecoveryCredential.fingerprint(context.getBean(JobRepository.class).findById(job).orElseThrow(), context.getBean(TaskRepository.class).findById(task).orElseThrow());
        long old = jdbc.queryForObject("""
                INSERT INTO task_attempt(task_id,worker_id,execution_round,attempt_number,status,lease_expires_at,assigned_at,started_at,finished_at,recovery_secret_hash,input_fingerprint)
                VALUES(?,?,1,1,'EXPIRED',now()-interval '1 second',now()-interval '10 seconds',now()-interval '9 seconds',now(),?,?) RETURNING id
                """, Long.class, task, oldWorker, RecoveryCredential.hash(secret), fingerprint);
        jdbc.update("UPDATE task SET current_attempt_id=? WHERE id=?", old, task);
        Class<?> assigned = Class.forName("io.rendergrid.worker.AssignedTask");
        Object oldAssignment = assigned.getConstructor(long.class, long.class, long.class, String.class, String.class, int.class, String.class, String.class, String.class, String.class, int.class)
                .newInstance(task, old, project, "fixture.blend", "Scene", 1, "CYCLES", "CPU", secret, fingerprint, 1);
        Object client = client();
        long worker = (Long) invoke(client, "register", new Class<?>[]{Integer.class, Long.class}, 2, 1024L * 1024 * 1024);
        invoke(client, "heartbeat", new Class<?>[]{long.class, List.class, Double.class, Long.class}, worker, List.of(), null, null);
        Object current = invoke(client, "claim", new Class<?>[]{long.class}, worker);
        check(current != null && (Long) invoke(current, "taskId", new Class<?>[]{}) == task, "다른 fixture가 배정됐습니다.");
        long attempt = (Long) invoke(current, "attemptId", new Class<?>[]{});
        invoke(client, "start", new Class<?>[]{long.class, long.class}, attempt, worker);
        return new Pair(job, task, old, oldAssignment, oldWorker, attempt, current, worker, client);
    }

    static Object client() throws Exception {
        Class<?> config = Class.forName("io.rendergrid.worker.WorkerConfiguration");
        Object configuration = config.getConstructor(String.class, URI.class, Path.class, String.class, String.class, Duration.class)
                .newInstance("issue143", base, root.resolve("workers"), "unused", token, Duration.ofSeconds(10));
        return Class.forName("io.rendergrid.worker.WorkerApiClient").getConstructor(config).newInstance(configuration);
    }
    static Local local(Object assignment, long worker, Path input, String name) throws Exception {
        Class<?> type = Class.forName("io.rendergrid.worker.ResultJournal");
        var constructor = type.getDeclaredConstructor(Path.class); constructor.setAccessible(true);
        Object journal = constructor.newInstance(root.resolve("workers").resolve(name));
        long attempt = (Long) invoke(assignment, "attemptId", new Class<?>[]{});
        Path directory = (Path) invoke(journal, "createDirectory", new Class<?>[]{long.class}, attempt);
        Object entry = invoke(journal, "prepare", new Class<?>[]{assignment.getClass(), long.class, Path.class}, assignment, worker, directory);
        String format = input.toString().endsWith("exr") ? "EXR" : "PNG";
        Path file = directory.resolve("output/result." + format.toLowerCase()); Files.createDirectory(file.getParent()); Files.copy(input, file);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
        entry = invoke(journal, "ready", new Class<?>[]{entry.getClass(), String.class}, entry, format);
        return new Local(journal, entry, assignment, worker, file, new ResultCandidateRequest((String) invoke(assignment, "inputFingerprint", new Class<?>[]{}), 1, format, Files.size(file), SharedResultAdapter.sha(file)));
    }
    static void stopped(Object client, Local local) throws Exception { invoke(client, "stopped", new Class<?>[]{local.entry().getClass()}, local.entry()); }
    static String secret(Local local) throws Exception { return (String) invoke(local.assignment(), "recoverySecret", new Class<?>[]{}); }
    static long attempt(Local local) throws Exception { return (Long) invoke(local.assignment(), "attemptId", new Class<?>[]{}); }
    static Ready prepare(Local local, String expected) throws Exception {
        JsonNode answer = rpc(local, "prepare", new SharedResultAdapter.Notice(local.worker(), null, local.result()), 200);
        check(expected.equals(answer.get("status").stringValue()), "prepare 판정이 다릅니다.");
        return answer.hasNonNull("relativeReadyKey") ? new Ready(answer.get("relativePartKey").stringValue(), answer.get("relativeReadyKey").stringValue()) : null;
    }
    static String finish(Local local, Ready ready, int code) throws Exception {
        JsonNode answer = rpc(local, "finish", new SharedResultAdapter.Notice(local.worker(), ready.ready(), local.result()), code);
        return answer.hasNonNull("status") ? answer.get("status").stringValue() : answer.get("code").stringValue();
    }
    static long copy(Local local, Ready ready, int failAfter, CountDownLatch paused, CountDownLatch released, AtomicBoolean cancelled) throws Exception {
        long copied = 0;
        try (InputStream input = Files.newInputStream(local.file()); FileChannel output = FileChannel.open(root.resolve("shared").resolve(ready.part()), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[65536];
            for (;;) {
                if (cancelled != null && cancelled.get()) throw new InjectedCopyFailure("copy 취소 대역");
                if (failAfter > 0 && copied >= failAfter) throw new InjectedCopyFailure("제한된 스트림 중단 대역");
                int n = input.read(buffer, 0, failAfter > 0 ? Math.min(buffer.length, failAfter - (int) copied) : buffer.length);
                if (n < 0) break;
                ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, n); while (bytes.hasRemaining()) output.write(bytes); copied += n;
                if (paused != null) { paused.countDown(); check(released.await(3, TimeUnit.SECONDS), "copy gate 해제 실패"); }
            }
            output.force(true);
        }
        Files.move(root.resolve("shared").resolve(ready.part()), root.resolve("shared").resolve(ready.ready()), StandardCopyOption.ATOMIC_MOVE);
        return copied;
    }

    static void candidate() throws Exception {
        try (Pair pair = pair()) {
            Local source = local(pair.oldAssignment(), pair.oldWorker(), root.resolve("fixture.exr"), "candidate");
            Object lease = jdbc.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?", Object.class, pair.oldAttempt());
            rpc(source, "prepare", new SharedResultAdapter.Notice(source.worker(), null, source.result()), 409);
            stopped(pair.client(), source);
            Ready ready = prepare(source, "UPLOAD"); long bytes = copy(source, ready, 0, null, null, null);
            check("ACCEPTED".equals(finish(source, ready, 200)) && "ACCEPTED".equals(finish(source, ready, 200)), "candidate 채택이 다릅니다.");
            assertOutput(pair, pair.oldAttempt(), source);
            check("EXPIRED".equals(jdbc.queryForObject("SELECT status FROM task_attempt WHERE id=?", String.class, pair.oldAttempt())), "과거 권한이 부활했습니다.");
            check(lease.equals(jdbc.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?", Object.class, pair.oldAttempt())), "과거 Lease가 바뀌었습니다.");
            check(jdbc.queryForObject("SELECT stop_requested_at IS NOT NULL FROM task_attempt WHERE id=?", Boolean.class, pair.currentAttempt()), "대체 실행 중단 요청이 없습니다.");
            Local current = local(pair.currentAssignment(), pair.currentWorker(), root.resolve("one.png"), "candidate-peer"); stopped(pair.client(), current);
            check("ALREADY_COMPLETED".equals(invoke(pair.client(), "cancelled", new Class<?>[]{long.class, long.class}, pair.currentAttempt(), pair.currentWorker())), "대체 실행 중단 확인이 다릅니다.");
            record("candidate_upload_adopt", Map.of("status", "PASS", "copiedBytes", bytes, "oldLeaseUnchanged", true, "sourceStoppedViaHttp", true, "replacementStopConfirmed", true));
        }
    }
    static void partialCopy() throws Exception {
        try (Pair pair = pair()) {
            Local local = local(pair.currentAssignment(), pair.currentWorker(), root.resolve("one.png"), "partial"); stopped(pair.client(), local);
            Ready failed = prepare(local, "NORMAL");
            try { copy(local, failed, 16, null, null, null); throw new AssertionError("중단되지 않았습니다."); }
            catch (InjectedCopyFailure expected) { check(Files.size(root.resolve("shared").resolve(failed.part())) == 16, "부분 크기가 다릅니다."); }
            finish(local, failed, 409); check(outputCount(pair) == 0, "part가 확정됐습니다."); verifyLocal(local);
            Ready retry = prepare(local, "NORMAL"); copy(local, retry, 0, null, null, null); check("ACCEPTED".equals(finish(local, retry, 200)), "복사 재시도가 실패했습니다.");
            assertOutput(pair, pair.currentAttempt(), local);
            record("partial_stream_retry", Map.of("status", "PASS", "fault", "INPUT_STREAM_EXCEPTION_NOT_PROCESS_KILL", "retainedPartBytes", 16));
        }
    }
    static void responseLossDouble() throws Exception {
        try (Pair pair = pair()) {
            Local local = local(pair.currentAssignment(), pair.currentWorker(), root.resolve("one.png"), "ack"); stopped(pair.client(), local);
            Ready ready = prepare(local, "NORMAL"); copy(local, ready, 0, null, null, null);
            JsonNode ignored = rpc(local, "finish", new SharedResultAdapter.Notice(local.worker(), ready.ready(), local.result()), 200);
            check("ACCEPTED".equals(ignored.get("status").stringValue()), "서버 처리가 실패했습니다.");
            // 실제 HTTP 응답은 도착했다. 애플리케이션이 처분을 기록하지 못한 경계만 재현한다.
            verifyLocal(local); check(outputCount(pair) == 1, "서버 커밋이 없습니다.");
            check("ACCEPTED".equals(finish(local, ready, 200)), "중복 통지가 다릅니다."); assertOutput(pair, pair.currentAttempt(), local);
            record("notify_ack_recording_loss_double", Map.of("status", "PASS_DOUBLE_ONLY", "tcpResponseLossTested", false, "additionalCopy", false));
        }
    }
    static void newerWins() throws Exception {
        try (Pair pair = pair()) {
            Local current = local(pair.currentAssignment(), pair.currentWorker(), root.resolve("two.png"), "newer"); stopped(pair.client(), current);
            Ready ready = prepare(current, "NORMAL"); copy(current, ready, 0, null, null, null); finish(current, ready, 200);
            Local old = local(pair.oldAssignment(), pair.oldWorker(), root.resolve("one.png"), "late"); stopped(pair.client(), old);
            check(!old.result().sha256().equals(current.result().sha256()), "반례 파일이 같아 구분되지 않습니다.");
            prepare(old, "ALREADY_COMPLETED"); assertOutput(pair, pair.currentAttempt(), current); verifyLocal(old);
            record("new_success_precedes_old", Map.of("status", "PASS", "differentResultBytes", true));
        }
    }
    static void contextRestart() throws Exception {
        try (Pair pair = pair()) {
            Local local = local(pair.oldAssignment(), pair.oldWorker(), root.resolve("one.png"), "restart"); stopped(pair.client(), local);
            Ready before = prepare(local, "UPLOAD"); copy(local, before, 0, null, null, null);
            context.close(); context = null; start();
            finish(local, before, 400); check(outputCount(pair) == 0, "발급 기록 소실 뒤 확정됐습니다.");
            var constructor = local.journal().getClass().getDeclaredConstructor(Path.class); constructor.setAccessible(true);
            Object fresh = constructor.newInstance(root.resolve("workers/restart"));
            List<?> entries = (List<?>) invoke(fresh, "entries", new Class<?>[]{}); check(entries.size() == 1, "저널 재읽기가 다릅니다.");
            Object recovered = entries.getFirst(); check(recovered != local.entry(), "이전 메모리 객체를 재사용했습니다.");
            invoke(fresh, "verify", new Class<?>[]{recovered.getClass()}, recovered);
            Object assignment = invoke(recovered, "task", new Class<?>[]{});
            Local resumed = new Local(fresh, recovered, assignment, (Long) invoke(recovered, "workerId", new Class<?>[]{}),
                    (Path) invoke(fresh, "output", new Class<?>[]{recovered.getClass()}, recovered),
                    new ResultCandidateRequest((String) invoke(assignment, "inputFingerprint", new Class<?>[]{}),
                            (Integer) invoke(assignment, "executionRound", new Class<?>[]{}), (String) invoke(recovered, "fileFormat", new Class<?>[]{}),
                            (Long) invoke(recovered, "fileSize", new Class<?>[]{}), (String) invoke(recovered, "sha256", new Class<?>[]{})));
            Ready after = prepare(resumed, "UPLOAD"); copy(resumed, after, 0, null, null, null); finish(resumed, after, 200); assertOutput(pair, pair.oldAttempt(), resumed);
            check(Files.exists(root.resolve("shared").resolve(before.ready())), "예전 ready가 자동 삭제됐습니다.");
            record("context_restart_reprepare", Map.of("status", "PASS_CONTEXT_ONLY", "processRestarted", false, "freshJournalRead", true, "oldReadyRetained", true));
        }
    }
    static void cancelDuringCopy() throws Exception {
        try (Pair pair = pair(); var executor = Executors.newSingleThreadExecutor()) {
            Local local = local(pair.currentAssignment(), pair.currentWorker(), root.resolve("one.png"), "cancel"); stopped(pair.client(), local);
            Ready ready = prepare(local, "NORMAL"); CountDownLatch paused = new CountDownLatch(1), released = new CountDownLatch(1); AtomicBoolean cancelled = new AtomicBoolean();
            var copying = executor.submit(() -> { try { copy(local, ready, 0, paused, released, cancelled); return false; } catch (InjectedCopyFailure expected) { return true; } });
            try {
                check(paused.await(3, TimeUnit.SECONDS), "copy gate가 없습니다.");
                request("/api/v1/jobs/" + pair.job() + "/cancel", "POST", "{}", 202);
                request("/api/v1/jobs/" + pair.job(), "DELETE", null, 409);
                check("CANCELLED".equals(finish(local, ready, 200)), "취소가 완료를 막지 못했습니다.");
                cancelled.set(true); released.countDown(); check(copying.get(3, TimeUnit.SECONDS), "copy가 닫히지 않았습니다.");
                check("CANCELLED".equals(invoke(pair.client(), "cancelled", new Class<?>[]{long.class, long.class}, pair.currentAttempt(), pair.currentWorker())), "중단 확인이 다릅니다.");
                request("/api/v1/jobs/" + pair.job(), "DELETE", null, 204); verifyLocal(local);
                record("cancel_and_delete_during_copy", Map.of("status", "PASS_LATCH", "writerClosedBeforeStopAck", true, "deleteBeforeAckHttp", 409));
            } finally { cancelled.set(true); released.countDown(); }
        }
    }
    static void lockCompetition() throws Exception {
        try (Pair pair = pair(); var executor = Executors.newFixedThreadPool(4)) {
            Local local = local(pair.currentAssignment(), pair.currentWorker(), root.resolve("one.png"), "lock"); stopped(pair.client(), local);
            Ready ready = prepare(local, "NORMAL"); copy(local, ready, 0, null, null, null); Gate active = new Gate(pair.currentAttempt()); gate = active;
            var finishing = executor.submit(() -> finish(local, ready, 200));
            try {
                check(active.entered.await(3, TimeUnit.SECONDS), "install gate가 없습니다.");
                var heartbeat = executor.submit(() -> timedRequest("/api/v1/internal/workers/" + pair.currentWorker() + "/heartbeat", "{\"availableSlots\":0,\"activeAttemptIds\":[" + pair.currentAttempt() + "]}", 200));
                var cancel = executor.submit(() -> timedRequest("/api/v1/jobs/" + pair.job() + "/cancel", "{}", 409));
                var claim = executor.submit(() -> timedRequest("/api/v1/internal/tasks/claim", "{\"workerId\":" + pair.currentWorker() + "}", 204));
                List<Map<String, Object>> waits = List.of(); long limit = System.nanoTime() + 1_000_000_000L;
                while (System.nanoTime() < limit) {
                    waits = jdbc.queryForList("SELECT pid,wait_event_type,wait_event FROM pg_stat_activity WHERE datname=current_database() AND ?=ANY(pg_blocking_pids(pid))", active.backend);
                    if (waits.size() >= 2) break; Thread.sleep(20);
                }
                long firstObserved = System.nanoTime(); Thread.sleep(100); long release = System.nanoTime(); active.released.countDown();
                check("ACCEPTED".equals(finishing.get(5, TimeUnit.SECONDS)), "완료 경합 결과가 다릅니다."); assertOutput(pair, pair.currentAttempt(), local);
                record("job_lock_competition", Map.of("status", waits.isEmpty() ? "PASS_REQUESTS_LOCK_NOT_OBSERVED" : "PASS_WITH_BLOCKER_OBSERVATION",
                        "observedWaiters", waits, "blockerPid", active.backend,
                        "heldGateLowerBoundMs", (release - active.enteredNanos) / 1e6,
                        "observedWaitWindowLowerBoundMs", waits.isEmpty() ? 0 : (release - firstObserved) / 1e6,
                        "heartbeatTotalMs", heartbeat.get(5, TimeUnit.SECONDS), "cancelTotalMs", cancel.get(5, TimeUnit.SECONDS), "claimTotalMs", claim.get(5, TimeUnit.SECONDS)));
            } finally { active.released.countDown(); gate = null; }
        }
    }

    static void assertOutput(Pair pair, long owner, Local local) throws Exception {
        Map<String, Object> row = jdbc.queryForMap("SELECT attempt_id,storage_path FROM render_output WHERE task_id=?", pair.task());
        Path file = root.resolve("shared").resolve(row.get("storage_path").toString());
        check(((Number) row.get("attempt_id")).longValue() == owner && local.result().sha256().equals(SharedResultAdapter.sha(file)), "결과 소유권/바이트가 다릅니다.");
        check(jdbc.queryForObject("SELECT current_attempt_id FROM task WHERE id=?", Long.class, pair.task()) == pair.currentAttempt(), "현재 실행 참조가 바뀌었습니다.");
        check("COMPLETED".equals(jdbc.queryForObject("SELECT status FROM task WHERE id=?", String.class, pair.task())), "Task가 완료되지 않았습니다.");
        check(outputCount(pair) == 1, "결과가 중복됐습니다."); verifyLocal(local);
        ownershipEvidence.add(Map.of("taskId", pair.task(), "outputAttemptId", owner, "currentAttemptId", pair.currentAttempt(),
                "expectedSha256", local.result().sha256(), "actualSha256", SharedResultAdapter.sha(file), "outputCount", outputCount(pair)));
        confirmed.add(Map.of("path", file.toString(), "sha", local.result().sha256()));
    }
    static long outputCount(Pair pair) { return jdbc.queryForObject("SELECT count(*) FROM render_output WHERE task_id=?", Long.class, pair.task()); }
    static void verifyLocal(Local local) throws Exception { invoke(local.journal(), "verify", new Class<?>[]{local.entry().getClass()}, local.entry()); }
    static JsonNode rpc(Local local, String action, SharedResultAdapter.Notice notice, int code) throws Exception {
        return JSON.readTree(request("/api/v1/internal/test/shared/" + attempt(local) + "/" + action, "POST", JSON.writeValueAsString(notice), code, secret(local)));
    }
    static String request(String path, String method, String body, int code) throws Exception { return request(path, method, body, code, null); }
    static String request(String path, String method, String body, int code, String secret) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            var builder = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token).header("Content-Type", "application/json");
            if (secret != null) builder.header("X-Recovery-Secret", secret);
            var response = http.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            check(response.statusCode() == code, "HTTP 상태가 다릅니다: " + response.statusCode()); return response.body();
        }
    }
    static double timedRequest(String path, String body, int code) throws Exception { long start = System.nanoTime(); request(path, "POST", body, code); return (System.nanoTime() - start) / 1e6; }
    static Object invoke(Object target, String method, Class<?>[] types, Object... args) throws Exception { return SharedResultSmoke.invoke(target, method, types, args); }
    static void check(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    static void record(String name, Map<String, Object> values) throws IOException {
        evidence.add(Map.of("case", name, "at", Instant.now().toString(), "observed", values));
        Files.writeString(root.resolve("progress-evidence.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("cases", evidence, "ownershipChecks", ownershipEvidence)));
    }
    static void png(Path file, int color) throws IOException { BufferedImage image = new BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB); image.setRGB(0, 0, color); ByteArrayOutputStream bytes = new ByteArrayOutputStream(); ImageIO.write(image, "png", bytes); Files.write(file, bytes.toByteArray()); }

    static final class Gate {
        final long attempt; final CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1); volatile int backend; volatile long enteredNanos;
        Gate(long attempt) { this.attempt = attempt; }
    }
    static final class InjectedCopyFailure extends IOException { InjectedCopyFailure(String message) { super(message); } }
    @TestConfiguration(proxyBeanMethods = false)
    static class Setup {
        @Bean SharedResultAdapter adapter(RenderGridProperties renderGridProperties, ResultCandidateService resultCandidateService, OutputStorage outputStorage, OutputService outputService, PlatformTransactionManager transactionManager) {
            return new SharedResultAdapter(renderGridProperties.outputsDirectory(), resultCandidateService, outputStorage, outputService, transactionManager);
        }
        @Bean @Primary OutputStorage observedStorage(RenderGridProperties properties, OutputValidator validator) {
            return new OutputStorage(properties, validator) {
                @Override public void install(long attempt, Path staged) throws IOException {
                    Gate active = gate;
                    if (active != null && active.attempt == attempt) {
                        active.backend = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class); active.enteredNanos = System.nanoTime(); active.entered.countDown();
                        try { check(active.released.await(4, TimeUnit.SECONDS), "Job Lock gate 해제 실패"); }
                        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException("gate 중단", failure); }
                    }
                    super.install(attempt, staged);
                }
            };
        }
        @Bean FilterRegistrationBean<Filter> noFilePut() { return new SharedResultSmoke.Setup().noFilePut(); }
    }
}
