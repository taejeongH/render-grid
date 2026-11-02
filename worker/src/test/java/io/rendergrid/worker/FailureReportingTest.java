package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class FailureReportingTest {
    @TempDir Path directory;

    @Test void workspaceCreationFailureStillReportsFailureAndPreservesOriginalCause() throws Exception {
        List<String> paths = new ArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/internal/", exchange -> {
            try {
                String action = exchange.getRequestURI().getPath();
                paths.add(action.substring(action.lastIndexOf('/') + 1));
                JsonNode report = JsonMapper.builder().build().readTree(exchange.getRequestBody().readAllBytes());
                assertEquals("PROJECT_PREPARATION_FAILED", report.get("failureReason").stringValue());
                exchange.sendResponseHeaders(204, -1);
            } finally { exchange.close(); }
        });
        server.start();
        Path blockedDirectory = Files.createFile(directory.resolve("file"));
        WorkerConfiguration config = new WorkerConfiguration("worker", URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                blockedDirectory, "blender", "token", Duration.ofSeconds(10));
        try (WorkerApiClient client = new WorkerApiClient(config)) {
            IOException original = assertThrows(IOException.class, () -> new BlenderExecution(config, client,
                    new AssignedTask(1, 1, 1, "scene.blend", "Scene", 1, "CYCLES", "CPU"), 1).run());
            assertNotNull(original.getMessage());
            assertEquals(List.of("execution", "fail"), paths);
        } finally { server.stop(0); }
    }

    @Test void reportsInvalidExecutableAndCorruptArchiveAfterDiagnosticsWithoutSubmittingOutput() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("scene.blend"));
            zip.write(new byte[]{1});
            zip.closeEntry();
        }
        for (byte[] archive : List.of(bytes.toByteArray(), new byte[]{1, 2, 3})) {
            List<String> paths = new ArrayList<>();
            List<JsonNode> failures = new ArrayList<>();
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v1/internal/", exchange -> {
                try {
                    String path = exchange.getRequestURI().getPath();
                    paths.add(path.substring(path.lastIndexOf('/') + 1));
                    if (path.endsWith("/archive")) {
                        exchange.sendResponseHeaders(200, archive.length);
                        exchange.getResponseBody().write(archive);
                    } else {
                        byte[] body = exchange.getRequestBody().readAllBytes();
                        if (path.endsWith("/fail")) failures.add(JsonMapper.builder().build().readTree(body));
                        exchange.sendResponseHeaders(204, -1);
                    }
                } finally { exchange.close(); }
            });
            server.start();
            WorkerConfiguration config = new WorkerConfiguration("worker", URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    directory, directory.resolve("missing-blender").toString(), "token", Duration.ofSeconds(10));
            try (WorkerApiClient client = new WorkerApiClient(config)) {
                assertThrows(IOException.class, () -> new BlenderExecution(config, client,
                        new AssignedTask(1, 1, 1, "scene.blend", "Scene", 1, "CYCLES", "CPU"), 1).run());
                assertEquals(1, failures.size());
                assertEquals(archive.length == 3 ? "PROJECT_INVALID" : "BLENDER_EXECUTABLE_INVALID",
                        failures.getFirst().get("failureReason").stringValue());
                assertEquals(List.of("log", "execution", "fail"), paths.subList(paths.size() - 3, paths.size()));
                assertFalse(paths.contains("output"));
                assertFalse(paths.contains("complete"));
            } finally { server.stop(0); }
        }
    }
}
