package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class SubmissionRecoveryTest {
    @TempDir Path directory;
    List<String> paths = new CopyOnWriteArrayList<>();
    AtomicBoolean completed = new AtomicBoolean();
    AtomicInteger stoppedFailures = new AtomicInteger();
    AtomicBoolean loseCompleteResponse = new AtomicBoolean();
    boolean candidateMode;
    String checkDecision;
    int stopRejection;
    String stopErrorCode;

    HttpServer server() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/internal/attempts/1/", exchange -> {
            try {
                String path = exchange.getRequestURI().getPath();
                paths.add(path);
                byte[] input = exchange.getRequestBody().readAllBytes();
                int status = 204;
                String body = null;
                if (path.contains("/candidate/")) assertEquals("s".repeat(43), exchange.getRequestHeaders().getFirst("X-Recovery-Secret"));
                if (path.endsWith("/stopped")) {
                    assertEquals("1", exchange.getRequestHeaders().getFirst("X-Recovery-Task-Id"));
                    if (stopRejection != 0) status = stopRejection;
                    else if (stoppedFailures.getAndUpdate(value -> Math.max(0, value - 1)) > 0) status = 503;
                    if (stopErrorCode != null) body = "{\"code\":\"" + stopErrorCode + "\"}";
                } else if (path.endsWith("/cancelled")) {
                    exchange.getResponseHeaders().add("X-Result-Disposition", "ALREADY_COMPLETED");
                } else if (path.endsWith("/check")) {
                    assertEquals(1, JsonMapper.builder().build().readTree(input).get("executionRound").intValue());
                    body = "{\"status\":\"" + (checkDecision != null ? checkDecision : completed.get() ? "ACCEPTED" : candidateMode ? "UPLOAD" : "NORMAL") + "\"}";
                    status = 200;
                } else if (path.endsWith("/output")) {
                    assertArrayEquals(new byte[]{1, 2, 3}, input);
                    status = 201;
                } else if (path.endsWith("/complete") || path.endsWith("/adopt")) {
                    completed.set(true);
                    status = loseCompleteResponse.getAndSet(false) ? 503 : 200;
                    body = path.endsWith("/complete") ? "{\"status\":\"COMPLETED\"}" : "{\"status\":\"ACCEPTED\"}";
                }
                byte[] output = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, output == null ? -1 : output.length);
                if (output != null) exchange.getResponseBody().write(output);
            } finally { exchange.close(); }
        });
        server.start();
        return server;
    }

    WorkerApiClient client(HttpServer server) {
        return new WorkerApiClient(new WorkerConfiguration("worker", URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                directory, "blender", "token", Duration.ofSeconds(10)));
    }

    SubmissionRecovery recovery(WorkerApiClient client) throws IOException {
        return new SubmissionRecovery(directory, client, new SubmissionConfiguration(new SubmissionRetry.Policy(10,
                Duration.ofMinutes(5), Duration.ofMillis(1), Duration.ofMillis(3), 0.2), 1024), delay -> {});
    }

    ResultJournal.Entry ready(SubmissionRecovery recovery) throws IOException {
        Path work = recovery.journal().createDirectory(1);
        var task = new AssignedTask(1, 1, 1, "scene.blend", "Scene", 1, "CYCLES", "CPU", "s".repeat(43), "f".repeat(64), 1);
        var entry = recovery.journal().prepare(task, 7, work);
        Files.createDirectory(work.resolve("output"));
        Files.write(work.resolve("output/result.png"), new byte[]{1, 2, 3});
        return recovery.journal().ready(entry, "PNG");
    }

    @Test void serverOutageRetriesSameFileAndLostCompleteResponseDoesNotRenderOrUploadAgain() throws Exception {
        HttpServer server = server();
        stoppedFailures.set(1);
        loseCompleteResponse.set(true);
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            recovery.submit(ready(recovery), () -> false);
            assertTrue(completed.get());
            assertEquals(1, paths.stream().filter(path -> path.endsWith("/output")).count());
            assertTrue(paths.size() <= 10);
            assertTrue(recovery.journal().entries().isEmpty());
        } finally { server.stop(0); }
    }

    @Test void exhaustedRoundPreservesFileAndRestartDiscoversItUsingCandidateApi() throws Exception {
        HttpServer server = server();
        stoppedFailures.set(100);
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var entry = ready(recovery);
            assertThrows(IOException.class, () -> recovery.submit(entry, () -> false));
            assertEquals(10, paths.size());
            assertTrue(Files.exists(recovery.journal().output(entry)));
            stoppedFailures.set(0);
            candidateMode = true;
            SubmissionRecovery restarted = recovery(client);
            assertTrue(restarted.recover());
            assertTrue(paths.stream().anyMatch(path -> path.endsWith("/candidate/adopt")));
            assertFalse(paths.stream().anyMatch(path -> path.endsWith("/complete")));
            assertTrue(restarted.journal().entries().isEmpty());
        } finally { server.stop(0); }
    }

    @Test void corruptRetainedBytesAreNotUploadedAndNeverDeleted() throws Exception {
        HttpServer server = server();
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var entry = ready(recovery);
            Files.write(recovery.journal().output(entry), new byte[]{4, 5, 6});
            assertFalse(recovery.recover());
            assertTrue(paths.isEmpty());
            assertTrue(Files.exists(recovery.journal().output(entry)));
        } finally { server.stop(0); }
    }

    @Test void ambiguousProcessIdentityBlocksClaimAndNeverFabricatesStopConfirmation() throws Exception {
        HttpServer server = server();
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var task = new AssignedTask(1, 1, 1, "scene.blend", "Scene", 1, "CYCLES", "CPU", "s".repeat(43), "f".repeat(64), 1);
            var entry = recovery.journal().prepare(task, 7, recovery.journal().createDirectory(1));
            recovery.journal().launch(entry, null);
            assertFalse(recovery.recover());
            assertTrue(paths.isEmpty());
            assertEquals("RENDERING", recovery.journal().entries().getFirst().phase());
        } finally { server.stop(0); }
    }

    @Test void retentionPressureBlocksClaimsWithoutRemovingFiles() throws Exception {
        HttpServer server = server();
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var entry = ready(recovery);
            Files.write(recovery.journal().directory(entry).resolve("large"), new byte[2048]);
            assertTrue(recovery.underPressure());
            assertTrue(Files.exists(recovery.journal().output(entry)));
        } finally { server.stop(0); }
    }

    @Test void authenticatedTerminalDispositionsCleanOnlyTheDedicatedResultDirectory() throws Exception {
        HttpServer server = server();
        try (WorkerApiClient client = client(server)) {
            for (String disposition : List.of("CANCELLED", "ROUND_CHANGED", "ALREADY_COMPLETED")) {
                checkDecision = disposition;
                SubmissionRecovery recovery = recovery(client);
                var entry = ready(recovery);
                Path untouched = Files.writeString(directory.resolve("existing-data"), "기존 자료");
                recovery.submit(entry, () -> false);
                assertTrue(recovery.journal().entries().isEmpty());
                assertEquals("기존 자료", Files.readString(untouched));
            }
        } finally { server.stop(0); }
    }

    @Test void authenticationRejectionDoesNotRetryOrDeleteTheResult() throws Exception {
        HttpServer server = server();
        stopRejection = 401;
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var entry = ready(recovery);
            assertThrows(WorkerApiException.class, () -> recovery.submit(entry, () -> false));
            assertEquals(1, paths.size());
            assertTrue(Files.exists(recovery.journal().output(entry)));
        } finally { server.stop(0); }
    }

    @Test void explicitStopDispositionRemovesLocalRecordBeforeDeletedJobCanBlockRestart() throws Exception {
        HttpServer server = server();
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var entry = ready(recovery);
            recovery.confirmCancellation(entry, client.cancelled(1, 7));
            assertTrue(recovery.journal().entries().isEmpty());
            stopRejection = 401;
            assertTrue(recovery(client).recover());
            assertEquals(1, paths.size());
            assertTrue(paths.getFirst().endsWith("/cancelled"));
        } finally { server.stop(0); }
    }

    @Test void successfulDiagnosticCanRestoreManifestAfterCrashBeforeReadyPublication() throws Exception {
        HttpServer server = server();
        candidateMode = true;
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var task = new AssignedTask(1, 1, 1, "scene.blend", "Scene", 1, "CYCLES", "CPU", "s".repeat(43), "f".repeat(64), 1);
            Path work = recovery.journal().createDirectory(1);
            recovery.journal().prepare(task, 7, work);
            Files.createDirectory(work.resolve("output"));
            Files.write(work.resolve("output/result.png"), new byte[]{1, 2, 3});
            Files.writeString(work.resolve("execution.json"), "{\"failureReason\":null,\"fileFormat\":\"PNG\",\"frame\":1,\"engine\":\"CYCLES\",\"device\":\"CPU\"}");
            assertTrue(recovery(client).recover());
            assertTrue(completed.get());
            assertTrue(recovery.journal().entries().isEmpty());
        } finally { server.stop(0); }
    }

    @Test void identifiedRemovedPastTargetIsHeldAcrossRestartAndStillCountsTowardPressure() throws Exception {
        HttpServer server = server();
        stopRejection = 404;
        stopErrorCode = "RESULT_RECOVERY_TARGET_REMOVED";
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var entry = ready(recovery);
            SubmissionHeldException held = assertThrows(SubmissionHeldException.class, () -> recovery.submit(entry, () -> false));
            assertInstanceOf(WorkerApiException.class, held.getCause());
            assertEquals("HELD_TARGET_REMOVED", recovery.journal().entries().getFirst().phase());
            assertTrue(Files.exists(recovery.journal().output(entry)));
            assertTrue(recovery(client).recover());
            assertEquals(1, paths.size());
            Files.write(recovery.journal().directory(entry).resolve("retained-data"), new byte[2048]);
            assertTrue(recovery.underPressure());
        } finally { server.stop(0); }
    }

    @Test void stopReportWithoutOutputRetriesLostResponseWithinTheSameBoundedRound() throws Exception {
        HttpServer server = server();
        stoppedFailures.set(1);
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var task = new AssignedTask(1, 1, 1, "scene.blend", "Scene", 1, "CYCLES", "CPU", "s".repeat(43), "f".repeat(64), 1);
            var entry = recovery.journal().prepare(task, 7, recovery.journal().createDirectory(1));
            recovery.journal().stopped(entry);
            assertTrue(recovery.recover());
            assertEquals(2, paths.size());
            assertTrue(paths.stream().allMatch(path -> path.endsWith("/candidate/stopped")));
            assertEquals("STOP_CONFIRMED", recovery.journal().entries().getFirst().phase());
        } finally { server.stop(0); }
    }

    @Test void genericNotFoundAndServerOutageAreNotRemovedTargetDispositions() throws Exception {
        HttpServer server = server();
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var entry = ready(recovery);
            stopRejection = 404;
            stopErrorCode = "NOT_FOUND";
            assertFalse(recovery.recover());
            assertEquals("PENDING", recovery.journal().entries().getFirst().phase());
            paths.clear();
            stopRejection = 503;
            stopErrorCode = "RESULT_RECOVERY_TARGET_REMOVED";
            assertFalse(recovery.recover());
            assertEquals(10, paths.size());
            assertEquals("PENDING", recovery.journal().entries().getFirst().phase());
            assertTrue(Files.exists(recovery.journal().output(entry)));
        } finally { server.stop(0); }
    }

    @Test void removedServerTargetCannotBypassUncertainPhysicalTermination() throws Exception {
        HttpServer server = server();
        stopRejection = 404;
        stopErrorCode = "RESULT_RECOVERY_TARGET_REMOVED";
        try (WorkerApiClient client = client(server)) {
            SubmissionRecovery recovery = recovery(client);
            var task = new AssignedTask(1, 1, 1, "scene.blend", "Scene", 1, "CYCLES", "CPU", "s".repeat(43), "f".repeat(64), 1);
            var entry = recovery.journal().prepare(task, 7, recovery.journal().createDirectory(1));
            recovery.journal().launch(entry, null);
            assertFalse(recovery.recover());
            assertEquals("RENDERING", recovery.journal().entries().getFirst().phase());
            assertTrue(paths.isEmpty());
        } finally { server.stop(0); }
    }
}
