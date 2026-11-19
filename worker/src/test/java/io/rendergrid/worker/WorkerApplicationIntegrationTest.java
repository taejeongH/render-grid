package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 실행 객체를 테스트가 재생성하지 않고 실제 main의 수신 루프를 별도 JVM에서 검증한다. */
@Tag("blender")
class WorkerApplicationIntegrationTest {
    @TempDir static Path root;
    static byte[] archive;

    @BeforeAll static void fixture() throws Exception {
        Path script = root.resolve("fixture.py"), log = root.resolve("fixture.log");
        try (var input = WorkerApplicationIntegrationTest.class.getResourceAsStream("/render/create_fixture.py")) { Files.copy(input, script); }
        Process process = new ProcessBuilder(System.getenv("BLENDER_EXECUTABLE"), "--background", "--factory-startup", "--disable-autoexec",
                "--python-exit-code", "20", "--python", script.toString(), "--", root.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try { assertTrue(process.waitFor(60, TimeUnit.SECONDS)); assertEquals(0, process.exitValue(), () -> read(log)); }
        finally { if (process.isAlive()) { process.destroyForcibly(); process.waitFor(); } }
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("scene.blend")); Files.copy(root.resolve("png.blend"), zip); zip.closeEntry();
        }
        archive = bytes.toByteArray();
    }

    @Test void committedReceiptResponseLossRecoversAutomaticallyInRealMainLoop() throws Exception { run(false); }
    @Test void preparationAndStopJournalFailureCanRedeliverWithoutStaleFileCollision() throws Exception { run(true); }

    private void run(boolean preparationFailure) throws Exception {
        Path work = Files.createTempDirectory(root, "worker-"), log = root.resolve(work.getFileName() + ".log");
        Path preserved = work.resolve("preserved");
        var mapper = JsonMapper.builder().build();
        var journal = new ResultJournal(work);
        var errors = new CopyOnWriteArrayList<Throwable>();
        var events = new CopyOnWriteArrayList<String>();
        var secrets = new CopyOnWriteArrayList<String>();
        var directoryName = new AtomicReference<String>();
        var receipts = new AtomicInteger(); var receives = new AtomicInteger(); var downloads = new AtomicInteger(); var starts = new AtomicInteger();
        var complete = new CountDownLatch(1); var activeHeartbeat = new CountDownLatch(1);
        var releasedHeartbeat = new CountDownLatch(1);
        var completedHeartbeat = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/api/v1/internal/", exchange -> {
                try {
                    String path = exchange.getRequestURI().getPath();
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    String output = null; int status = 204;
                    if (path.endsWith("/register")) { status = 201; output = "{\"workerId\":7}"; }
                    else if (path.endsWith("/heartbeat")) {
                        var snapshot = mapper.readTree(body);
                        if (!snapshot.get("activeAttemptIds").isEmpty()) { events.add("ACTIVE"); activeHeartbeat.countDown(); }
                        else if (receipts.get() > 0 && snapshot.get("availableSlots").intValue() == 1) {
                            events.add("RELEASED"); releasedHeartbeat.countDown();
                            if (complete.getCount() == 0) completedHeartbeat.countDown();
                        }
                        status = 200; output = "{\"renewedLeases\":[],\"rejectedAttemptIds\":[],\"cancelAttemptIds\":[]}";
                    } else if (path.endsWith("/receive") && exchange.getRequestMethod().equals("POST")) {
                        if (complete.getCount() == 0) { Thread.sleep(100); }
                        else {
                            int count = receives.incrementAndGet(); events.add("RECEIVE_" + count);
                            if (count == 2) {
                                assertTrue(releasedHeartbeat.await(5, TimeUnit.SECONDS));
                                if (preparationFailure) Files.move(preserved, work.resolve("result-recovery").resolve(directoryName.get()));
                            }
                            status = 200;
                            output = mapper.writeValueAsString(new ReceivedTask(1, 2, Instant.now().plusSeconds(60), 1,
                                    "scene.blend", "선택 Scene", -2, "CYCLES", "CPU", "a".repeat(64), 1));
                        }
                    } else if (path.endsWith("/received")) {
                        int count = receipts.incrementAndGet(); events.add("ACK_" + count);
                        var entry = journal.entries().getFirst();
                        assertEquals("RECEIVED_LOCAL", entry.phase()); assertEquals(7, entry.workerId());
                        secrets.add(exchange.getRequestHeaders().getFirst("X-Recovery-Secret"));
                        assertEquals(entry.task().recoverySecret(), secrets.getLast());
                        if (count == 1) {
                            directoryName.set(entry.directoryName());
                            assertTrue(activeHeartbeat.await(5, TimeUnit.SECONDS));
                            if (!preparationFailure) {
                                // 바인딩 후 응답 헤더도 보내지 않고 연결을 닫아 확인 응답 전체를 유실시킨다.
                                return;
                            }
                        } else { assertEquals(directoryName.get(), entry.directoryName()); assertEquals(secrets.getFirst(), secrets.getLast()); }
                    } else if (path.endsWith("/archive")) {
                        int count = downloads.incrementAndGet(); events.add("ARCHIVE_" + count);
                        if (preparationFailure && count == 1) {
                            // 준비 실패 뒤 종료 저널도 저장할 수 없는 경계만 주입한다. 이전 수신 파일은 보존한다.
                            Files.move(work.resolve("result-recovery").resolve(directoryName.get()), preserved);
                            status = 503;
                        } else { exchange.sendResponseHeaders(200, archive.length); exchange.getResponseBody().write(archive); return; }
                    } else if (path.endsWith("/start")) { starts.incrementAndGet(); events.add("START"); }
                    else if (path.endsWith("/fail")) { status = 503; }
                    else if (path.endsWith("/check")) { status = 200; output = "{\"status\":\"NORMAL\"}"; }
                    else if (path.endsWith("/output")) { status = 201; }
                    else if (path.endsWith("/complete")) { status = 200; output = "{\"status\":\"COMPLETED\"}"; complete.countDown(); }
                    byte[] response = output == null ? null : output.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, response == null ? -1 : response.length);
                    if (response != null) exchange.getResponseBody().write(response);
                } catch (Throwable failure) { errors.add(failure); }
                finally {
                    // 최초 확인에서는 응답 없이 닫는 동작 자체가 의도한 HTTP 장애다.
                    exchange.close();
                }
            });
            server.start();
            var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", System.getProperty("worker.runtime.classpath"), WorkerApplication.class.getName()));
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
            builder.environment().putAll(Map.of("SERVER_URL", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "WORKER_NAME", "review-118", "WORKER_WORK_DIRECTORY", work.toString(), "INTERNAL_API_TOKEN", "test-token",
                    "WORKER_ASSIGNMENT_MODE", "CENTRAL_LONG_POLL", "WORKER_HEARTBEAT_INTERVAL_SECONDS", "1",
                    "WORKER_CLAIM_INTERVAL_MILLIS", "50", "BLENDER_EXECUTABLE", System.getenv("BLENDER_EXECUTABLE")));
            Process worker = builder.start();
            try {
                assertTrue(complete.await(30, TimeUnit.SECONDS), () -> "완료 실패: " + events + "\n" + read(log));
                assertTrue(errors.isEmpty(), errors::toString);
                assertTrue(receives.get() >= 2); assertEquals(2, receipts.get()); assertEquals(1, starts.get());
                assertEquals(preparationFailure ? 2 : 1, downloads.get());
                assertTrue(events.indexOf("RELEASED") < events.indexOf("RECEIVE_2"));
                assertTrue(events.indexOf("ACK_2") < events.indexOf("START"));
                assertFalse(read(log).contains("FileAlreadyExistsException"));
                assertTrue(completedHeartbeat.await(5, TimeUnit.SECONDS), "완료 후 슬롯 반환 Heartbeat가 없습니다.");
                assertTrue(journal.entries().isEmpty(), "완료 응답 이후 로컬 결과 정리가 끝나지 않았습니다.");
            } finally {
                worker.destroy();
                if (!worker.waitFor(10, TimeUnit.SECONDS)) { worker.destroyForcibly(); worker.waitFor(); }
                server.stop(0);
            }
        }
    }

    private static String read(Path file) { try { return Files.readString(file); } catch (IOException failure) { return failure.toString(); } }
}
