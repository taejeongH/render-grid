package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@Tag("blender")
class BlenderExecutionIntegrationTest {
    @TempDir static Path root;
    static String blender;
    HttpServer server;
    List<String> paths = new CopyOnWriteArrayList<>();
    List<byte[]> logs = new CopyOnWriteArrayList<>();
    List<JsonNode> reports = new CopyOnWriteArrayList<>();
    List<byte[]> outputs = new CopyOnWriteArrayList<>();
    final CountDownLatch cancellationConfirmed = new CountDownLatch(1);
    byte[] archive;
    WorkerConfiguration configuration;

    @BeforeAll static void fixture() throws Exception {
        blender = System.getenv("BLENDER_EXECUTABLE");
        Path script = root.resolve("fixture.py");
        try (var source = BlenderExecutionIntegrationTest.class.getResourceAsStream("/render/create_fixture.py")) { Files.copy(source, script); }
        Path log = root.resolve("fixture.log");
        Process process = new ProcessBuilder(blender, "--background", "--factory-startup", "--disable-autoexec", "--python-exit-code", "20",
                "--python", script.toString(), "--", root.toString()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> read(log));
        } finally { if (process.isAlive()) { process.destroyForcibly(); process.waitFor(); } }
    }

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/internal/", exchange -> {
            try {
                assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
                String path = exchange.getRequestURI().getPath();
                paths.add(path);
                if (path.endsWith("/archive")) {
                    exchange.sendResponseHeaders(200, archive.length);
                    exchange.getResponseBody().write(archive);
                } else {
                    if (!path.contains("/candidate/")) assertEquals("1", exchange.getRequestHeaders().getFirst("X-Worker-Id"));
                    else assertNotNull(exchange.getRequestHeaders().getFirst("X-Recovery-Secret"));
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    if (path.endsWith("/cancelled")) cancellationConfirmed.countDown();
                    if (path.endsWith("/log")) logs.add(body);
                    if (path.endsWith("/execution")) reports.add(JsonMapper.builder().build().readTree(body));
                    if (path.endsWith("/receive")) {
                        var received = new ReceivedTask(1, 2, Instant.now().plusSeconds(60), 1, "장면 공백/scene.blend", "선택 Scene", -2,
                                "CYCLES", "CPU", "a".repeat(64), 1);
                        byte[] response = JsonMapper.builder().build().writeValueAsBytes(received);
                        exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
                    } else if (path.endsWith("/check")) {
                        byte[] response = "{\"status\":\"NORMAL\"}".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
                    } else if (path.endsWith("/output")) {
                        outputs.add(body);
                        exchange.sendResponseHeaders(201, -1);
                    } else if (path.endsWith("/complete")) {
                        assertTrue(new String(body, StandardCharsets.UTF_8).contains("fileFormat"));
                        byte[] result = "{\"taskId\":1,\"status\":\"COMPLETED\"}".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, result.length);
                        exchange.getResponseBody().write(result);
                    } else exchange.sendResponseHeaders(204, -1);
                }
            } finally { exchange.close(); }
        });
        server.start();
        Path work = Files.createTempDirectory(root, "Worker 한글 공백-");
        configuration = new WorkerConfiguration("worker", URI.create("http://127.0.0.1:" + server.getAddress().getPort()), work,
                blender, "test-token", Duration.ofSeconds(10));
    }

    @AfterEach void stop() { server.stop(0); }

    void select(String name) throws Exception {
        Path zipFile = Files.createTempFile(root, "project", ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipFile))) {
            zip.putNextEntry(new ZipEntry("장면 공백/scene.blend"));
            Files.copy(root.resolve(name + ".blend"), zip);
            zip.closeEntry();
        }
        archive = Files.readAllBytes(zipFile);
    }

    AssignedTask task(long id) { return new AssignedTask(1, id, 1, "장면 공백/scene.blend", "선택 Scene", -2, "CYCLES", "CPU"); }

    @Test void centralReceiptAcknowledgesBeforeRealBlenderAndUsesExistingResultRecovery() throws Exception {
        select("png");
        try (var client = new WorkerApiClient(configuration); var receiver = new WorkerTaskReceiver(configuration, 1);
             var slot = new WorkerExecutionSlot()) {
            var recovery = new SubmissionRecovery(configuration.workDirectory(), client, SubmissionConfiguration.fromEnvironment(Map.of()));
            var received = receiver.receive();
            var entry = recovery.journal().receive(received, 1);
            slot.submit(received.attemptId(), new WorkerDeliveryExecution(configuration, client, recovery, entry))
                    .toCompletableFuture().get(60, TimeUnit.SECONDS);
            assertTrue(recovery.journal().entries().isEmpty());
            assertEquals(1, outputs.size());
            assertTrue(reports.getFirst().get("failureReason").isNull());
            assertTrue(paths.indexOf("/api/v1/internal/attempts/2/received") < paths.indexOf("/api/v1/internal/projects/1/archive"));
            assertTrue(paths.indexOf("/api/v1/internal/attempts/2/received") < paths.indexOf("/api/v1/internal/attempts/2/start"));
            assertTrue(paths.contains("/api/v1/internal/attempts/2/candidate/stopped"));
            assertEquals(1, slot.availableSlots());
        }
    }

    @Test void rendersPngExrAndMultilayerWithSceneSettingsAndSeparateWorkspaces() throws Exception {
        List<Path> workspaces = new ArrayList<>();
        try (WorkerApiClient client = new WorkerApiClient(configuration)) {
            long id = 1;
            for (String format : List.of("png", "exr", "multilayer")) {
                select(format);
                byte[] original = Files.readAllBytes(root.resolve(format + ".blend"));
                new BlenderExecution(configuration, client, task(id++), 1).run();
                JsonNode report = reports.getLast();
                assertTrue(report.get("failureReason").isNull(), report::toString);
                assertEquals(0, report.get("exitCode").intValue());
                assertTrue(report.get("durationMillis").longValue() > 0);
                assertArrayEquals(original, Files.readAllBytes(root.resolve(format + ".blend")));
            }
        }
        try (var directories = Files.list(configuration.workDirectory())) { workspaces.addAll(directories.toList()); }
        assertEquals(3, workspaces.size());
        for (Path workspace : workspaces) {
            JsonNode result = JsonMapper.builder().build().readTree(workspace.resolve("execution.json").toFile());
            assertEquals("CYCLES", result.get("engine").stringValue());
            assertEquals("CPU", result.get("device").stringValue());
            assertEquals(-2, result.get("frame").intValue());
            assertEquals("Camera", result.get("camera").stringValue());
            assertEquals(24, result.get("resolutionX").intValue());
            assertEquals(20, result.get("resolutionY").intValue());
            assertEquals(50, result.get("resolutionPercentage").intValue());
            assertEquals(2, result.get("samples").intValue());
            String extension = result.get("fileFormat").stringValue().equals("PNG") ? "png" : "exr";
            byte[] output = Files.readAllBytes(workspace.resolve("output/result." + extension));
            assertTrue(output.length > 8);
            assertEquals(extension.equals("png") ? 137 : 118, Byte.toUnsignedInt(output[0]));
            if (result.get("fileFormat").stringValue().equals("OPEN_EXR_MULTILAYER")) {
                assertTrue(exrChannels(output).stream().anyMatch(name -> name.contains("UserAOV")), () -> "다중 레이어 EXR 채널: " + exrChannels(output));
            }
        }
        assertEquals(3, logs.size());
        assertEquals(3, outputs.size());
        assertEquals(3, paths.stream().filter(path -> path.endsWith("/complete")).count());
        for (byte[] uploaded : outputs) {
            assertTrue(workspaces.stream().anyMatch(workspace -> {
                try {
                    Path png = workspace.resolve("output/result.png");
                    return Arrays.equals(uploaded, Files.readAllBytes(Files.exists(png) ? png : workspace.resolve("output/result.exr")));
                } catch (IOException failure) { throw new IllegalStateException("결과 파일을 읽을 수 없습니다.", failure); }
            }));
        }
        assertFalse(Files.exists(root.resolve("금지 출력")));
        assertTrue(logs.stream().allMatch(log -> log.length > 0));
        assertEquals(3, paths.stream().filter(path -> path.endsWith("/start")).count());
    }

    @Test void stopsRealProcessBeforeReleasingSingleSlot() throws Exception {
        select("slow");
        try (WorkerApiClient client = new WorkerApiClient(configuration); WorkerExecutionSlot slot = new WorkerExecutionSlot()) {
            BlenderExecution execution = new BlenderExecution(configuration, client, task(7), 1);
            var result = slot.submit(7, execution).toCompletableFuture();
            ProcessHandle handle = null;
            var processField = BlenderExecution.class.getDeclaredField("process");
            processField.setAccessible(true);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (handle == null && System.nanoTime() < deadline && !result.isDone()) {
                synchronized (execution) {
                    Process process = (Process) processField.get(execution);
                    if (process != null) handle = process.toHandle();
                }
                if (handle == null) Thread.sleep(25);
            }
            assertNotNull(handle, "실제 Blender 프로세스가 시작되어야 합니다.");
            boolean rendering = false;
            while (!rendering && System.nanoTime() < deadline && !result.isDone()) {
                try (var files = Files.walk(configuration.workDirectory())) {
                    rendering = files.filter(path -> path.getFileName().toString().equals("blender.log"))
                            .anyMatch(path -> read(path).contains("RenderGrid: CYCLES CPU"));
                }
                if (!rendering) Thread.sleep(25);
            }
            assertTrue(rendering, "Blender 렌더링 시작을 확인해야 합니다.");
            assertThrows(IllegalStateException.class, () -> slot.submit(8, new BlenderExecution(configuration, client, task(8), 1)));
            slot.cancelAndConfirm(7);
            assertThrows(ExecutionException.class, () -> result.get(15, TimeUnit.SECONDS));
            assertTrue(cancellationConfirmed.await(5, TimeUnit.SECONDS));
            assertFalse(handle.isAlive());
            assertTrue(slot.activeAttemptIds().isEmpty());
            assertEquals("EXECUTION_INTERRUPTED", reports.getLast().get("failureReason").stringValue());
            assertFalse(paths.stream().anyMatch(path -> path.endsWith("/fail")));
            assertTrue(outputs.isEmpty());
        }
    }

    @Test void reportsMissingAssetUnsupportedMovieAndInvalidExecutableWithoutSwallowingCause() throws Exception {
        try (WorkerApiClient client = new WorkerApiClient(configuration)) {
            select("missing");
            new BlenderExecution(configuration, client, task(4), 1).run();
            assertEquals("ASSET_MISSING", reports.getLast().get("failureReason").stringValue());
            assertNotEquals(0, reports.getLast().get("exitCode").intValue());
            select("movie");
            new BlenderExecution(configuration, client, task(5), 1).run();
            assertEquals("OUTPUT_FORMAT_UNSUPPORTED", reports.getLast().get("failureReason").stringValue());
            WorkerConfiguration invalid = new WorkerConfiguration("worker", configuration.serverUrl(), configuration.workDirectory(),
                    root.resolve("missing-executable").toString(), "test-token", Duration.ofSeconds(10));
            select("png");
            assertThrows(IOException.class, () -> new BlenderExecution(invalid, client, task(6), 1).run());
            assertEquals("BLENDER_EXECUTABLE_INVALID", reports.getLast().get("failureReason").stringValue());
            assertTrue(reports.getLast().get("exitCode").isNull());
            assertTrue(new String(logs.getLast()).contains("IOException"));
            select("external");
            new BlenderExecution(configuration, client, task(9), 1).run();
            assertEquals("ASSET_EXTERNAL", reports.getLast().get("failureReason").stringValue());
            select("failure");
            new BlenderExecution(configuration, client, task(10), 1).run();
            assertEquals("RENDER_ERROR", reports.getLast().get("failureReason").stringValue());
            for (long attemptId : List.of(4L, 5L, 6L, 9L, 10L)) {
                assertTrue(paths.contains("/api/v1/internal/attempts/" + attemptId + "/fail"));
            }
            assertTrue(outputs.isEmpty());
        }
    }

    private static List<String> exrChannels(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        boolean multipart = (buffer.getInt(4) & 0x1000) != 0;
        List<String> channels = new ArrayList<>();
        buffer.position(8);
        do {
            while (buffer.hasRemaining()) {
                String name = zeroTerminated(buffer);
                if (name.isEmpty()) break;
                String type = zeroTerminated(buffer);
                int size = buffer.getInt();
                int end = buffer.position() + size;
                if (name.equals("channels") && type.equals("chlist")) {
                    while (buffer.position() < end) {
                        String channel = zeroTerminated(buffer);
                        if (channel.isEmpty()) break;
                        channels.add(channel);
                        buffer.position(buffer.position() + 16);
                    }
                }
                buffer.position(end);
            }
        } while (multipart && buffer.hasRemaining() && buffer.get(buffer.position()) != 0);
        return channels;
    }

    private static String zeroTerminated(ByteBuffer buffer) {
        var value = new ByteArrayOutputStream();
        byte next;
        while ((next = buffer.get()) != 0) value.write(next);
        return value.toString(StandardCharsets.UTF_8);
    }

    private static String read(Path file) {
        try { return Files.readString(file); }
        catch (Exception failure) { throw new IllegalStateException("테스트 로그를 읽을 수 없습니다.", failure); }
    }
}
