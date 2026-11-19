package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkerDeliveryExecutionTest {
    @TempDir Path directory;

    private ReceivedTask task() {
        return new ReceivedTask(1, 2, Instant.now().plusSeconds(60), 3, "scene.blend", "Scene", 1,
                "CYCLES", "CPU", "a".repeat(64), 1);
    }
    private WorkerConfiguration config(HttpServer server) {
        return new WorkerConfiguration("test", URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                directory, "missing-blender", "token", Duration.ofSeconds(10));
    }
    private SubmissionRecovery recovery(WorkerApiClient client) throws IOException {
        return new SubmissionRecovery(directory, client, new SubmissionConfiguration(new SubmissionRetry.Policy(2,
                Duration.ofSeconds(1), Duration.ofMillis(1), Duration.ofMillis(2), 0), 1024 * 1024), delay -> {});
    }

    @Test void duplicateReceiptReusesSecretAndLaunchedIntentCannotBeExecutedAgain() throws Exception {
        var journal = new ResultJournal(directory);
        var first = journal.receive(task(), 7);
        var second = new ResultJournal(directory).receive(task(), 7);
        assertEquals(first.task().recoverySecret(), second.task().recoverySecret());
        assertEquals(first.directoryName(), second.directoryName());
        assertFalse(first.toString().contains(first.task().recoverySecret()));
        assertThrows(IOException.class, () -> journal.receive(task(), 8));
        journal.launch(journal.acknowledged(second), null);
        assertThrows(IOException.class, () -> journal.receive(task(), 7));
        assertEquals(1, journal.entries().size());
    }

    @Test void failedAckDoesNotPrepareOrStartAndRetryUsesDurableSecret() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>(), secrets = new CopyOnWriteArrayList<>();
        AtomicInteger acknowledgements = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                String path = exchange.getRequestURI().getPath(); paths.add(path);
                exchange.getRequestBody().readAllBytes();
                if (path.endsWith("/received")) {
                    secrets.add(exchange.getRequestHeaders().getFirst("X-Recovery-Secret"));
                    exchange.sendResponseHeaders(acknowledgements.incrementAndGet() == 1 ? 503 : 204, -1);
                } else exchange.sendResponseHeaders(503, -1);
            } finally { exchange.close(); }
        });
        server.start();
        try (var client = new WorkerApiClient(config(server))) {
            var recovery = recovery(client);
            var first = recovery.journal().receive(task(), 7);
            assertThrows(IOException.class, () -> new WorkerDeliveryExecution(config(server), client, recovery, first).run());
            assertEquals(List.of("/api/v1/internal/attempts/2/received"), paths);
            assertEquals("RECEIVED_LOCAL", recovery.journal().entries().getFirst().phase());
            var repeated = recovery.journal().receive(task(), 7);
            assertThrows(IOException.class, () -> new WorkerDeliveryExecution(config(server), client, recovery, repeated).run());
            assertEquals(List.of(first.task().recoverySecret(), first.task().recoverySecret()), secrets);
            assertEquals("/api/v1/internal/projects/3/archive", paths.get(2));
            // 보통의 준비 실패는 종료 기록을 남긴다. 재전달이 이 기록을 넘어 같은 Attempt를 기동하면 안 된다.
            assertEquals("STOPPED", recovery.journal().entries().getFirst().phase());
            assertThrows(IOException.class, () -> recovery.journal().receive(task(), 7));
            var old = task();
            var replacement = new ReceivedTask(old.taskId(), 3, old.leaseExpiresAt(), old.projectId(), old.blendFile(),
                    old.sceneName(), old.frameNumber(), old.renderEngine(), old.device(), old.inputFingerprint(), old.executionRound());
            var newEntry = recovery.journal().receive(replacement, 7);
            assertNotEquals(first.directoryName(), newEntry.directoryName());
        } finally { server.stop(0); }
    }

    @Test void restartAbandonsOnlyUnlaunchedReceiptsWithoutCallingStoppedOrBlockingNewWorker() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/", exchange -> { requests.incrementAndGet(); exchange.sendResponseHeaders(409, -1); exchange.close(); });
        server.start();
        try (var client = new WorkerApiClient(config(server))) {
            var recovery = recovery(client);
            recovery.journal().acknowledged(recovery.journal().receive(task(), 7));
            var restarted = recovery(client);
            assertTrue(restarted.recover());
            assertEquals("ABANDONED_BEFORE_LAUNCH", restarted.journal().entries().getFirst().phase());
            assertTrue(restarted.recover()); assertEquals(0, requests.get());
            assertThrows(IOException.class, () -> restarted.journal().receive(task(), 8));
            assertTrue(restarted.journal().retainedBytes() > 0);
        } finally { server.stop(0); }
    }

    @Test void localReceiptWriteFailureCannotYieldAnExecutableEntry() throws Exception {
        var journal = new ResultJournal(directory);
        Path root = directory.resolve("result-recovery");
        Files.delete(root); Files.createFile(root);
        assertThrows(IOException.class, () -> journal.receive(task(), 7));
    }

    @Test void ackCommittedButLocalAckWriteFailedDoesNotStartPreparation() throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Path preserved = directory.resolve("preserved-receipt");
        try (var client = new WorkerApiClient(config(server))) {
            var recovery = recovery(client);
            var entry = recovery.journal().receive(task(), 7);
            server.createContext("/", exchange -> {
                try {
                    paths.add(exchange.getRequestURI().getPath()); exchange.getRequestBody().readAllBytes();
                    // 응답 직전 기존 수신 파일을 보존한 채 원래 쓰기 경로를 없애 ACK 기록 실패를 주입한다.
                    Files.move(recovery.journal().directory(entry), preserved);
                    exchange.sendResponseHeaders(204, -1);
                } finally { exchange.close(); }
            });
            server.start();
            assertThrows(IOException.class, () -> new WorkerDeliveryExecution(config(server), client, recovery, entry).run());
            assertEquals(List.of("/api/v1/internal/attempts/2/received"), paths);
            assertTrue(Files.readString(preserved.resolve("submission.json")).contains("RECEIVED_LOCAL"));
        } finally { server.stop(0); }
    }

    @Test void ackPendingKeepsSlotAndCancellationPreventsPreparationEvenAfterAck() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        List<String> paths = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            try {
                paths.add(exchange.getRequestURI().getPath());
                if (exchange.getRequestURI().getPath().endsWith("/received")) {
                    entered.countDown();
                    try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
                    catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException("테스트 중단", failure); }
                }
                exchange.sendResponseHeaders(204, -1);
            } finally { exchange.close(); }
        });
        server.start();
        try (var client = new WorkerApiClient(config(server)); var slot = new WorkerExecutionSlot()) {
            var recovery = recovery(client);
            var entry = recovery.journal().receive(task(), 7);
            var future = slot.submit(2, new WorkerDeliveryExecution(config(server), client, recovery, entry)).toCompletableFuture();
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertEquals(List.of(2L), slot.activeAttemptIds()); assertEquals(0, slot.availableSlots());
                slot.cancel(2); release.countDown();
                assertThrows(ExecutionException.class, () -> future.get(3, TimeUnit.SECONDS));
                assertEquals(List.of("/api/v1/internal/attempts/2/received"), paths);
            } finally { release.countDown(); }
        } finally { server.stop(0); }
    }
}
