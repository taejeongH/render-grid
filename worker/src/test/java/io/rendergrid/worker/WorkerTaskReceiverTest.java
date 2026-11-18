package io.rendergrid.worker;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

class WorkerTaskReceiverTest {
    HttpServer server;
    ExecutorService executor;
    WorkerConfiguration workerConfiguration;

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.start();
        workerConfiguration = new WorkerConfiguration("test", URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                Path.of("test-work"), "blender", "test-token", Duration.ofMillis(100));
    }

    @AfterEach void stop() { server.stop(0); executor.shutdownNow(); }

    private WorkerTaskReceiver receiver() {
        return new WorkerTaskReceiver(workerConfiguration, 1, Duration.ofMillis(1), Duration.ofMillis(2));
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
        if (status != 204) exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test void waitLongerThanOrdinaryTimeoutKeepsIndependentHeartbeatsRunning() throws Exception {
        AtomicInteger heartbeats = new AtomicInteger();
        CountDownLatch waiting = new CountDownLatch(1);
        server.createContext("/api/v1/internal/tasks/receive", exchange -> {
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals("1", exchange.getRequestHeaders().getFirst("X-Worker-Id"));
            waiting.countDown();
            try { Thread.sleep(5_500); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            respond(exchange, 204, "");
        });
        server.createContext("/api/v1/internal/workers/1/heartbeat", exchange -> {
            heartbeats.incrementAndGet();
            respond(exchange, 200, "{\"renewedLeases\":[],\"rejectedAttemptIds\":[],\"cancelAttemptIds\":[]}");
        });
        try (var receiver = receiver(); var api = new WorkerApiClient(workerConfiguration);
             var slot = new WorkerExecutionSlot(); var heartbeat = new WorkerHeartbeat(api, slot, 1, Duration.ofMillis(100))) {
            Future<ReceivedTask> result = executor.submit(receiver::receive);
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            assertNull(result.get(8, TimeUnit.SECONDS));
            assertTrue(heartbeats.get() >= 5);
        }
    }

    @Test void retriesTransientErrorsButReturnsNormal204WithoutBackoff() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/api/v1/internal/tasks/receive", exchange -> {
            if (exchange.getRequestMethod().equals("DELETE")) { respond(exchange, 204, ""); return; }
            if (requests.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                respond(exchange, 503, "{\"code\":\"INTERNAL_SERVER_ERROR\"}");
            } else respond(exchange, 204, "");
        });
        try (var receiver = receiver()) {
            long started = System.nanoTime();
            assertNull(receiver.receive());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() >= 1_000);
            assertEquals(2, requests.get());
            assertNull(receiver.receive());
            assertEquals(3, requests.get());
        }
    }

    @Test void rejectsAuthenticationModeAndDuplicateErrorsWithoutRetrying() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger status = new AtomicInteger(401);
        server.createContext("/api/v1/internal/tasks/receive", exchange -> {
            if (exchange.getRequestMethod().equals("DELETE")) { respond(exchange, 204, ""); return; }
            requests.incrementAndGet();
            respond(exchange, status.get(), "{\"code\":\"TASK_RECEIVE_DISABLED\"}");
        });
        try (var receiver = receiver()) {
            for (int code : new int[]{401, 409, 400}) {
                status.set(code);
                var failure = assertThrows(WorkerApiException.class, receiver::receive);
                assertEquals(code, failure.statusCode());
            }
            assertEquals(3, requests.get());
        }
    }

    @Test void cancellationFailureKeepsOldGenerationUntilItCanBeReleased() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        AtomicInteger cancellations = new AtomicInteger();
        server.createContext("/api/v1/internal/tasks/receive", exchange -> {
            if (exchange.getRequestMethod().equals("DELETE")) {
                int count = cancellations.incrementAndGet();
                assertEquals(1, posts.get());
                respond(exchange, count < 3 ? 503 : 204, "");
                return;
            }
            respond(exchange, posts.incrementAndGet() == 1 ? 503 : 204, "");
        });
        try (var receiver = receiver()) {
            assertNull(receiver.receive());
            assertEquals(2, posts.get());
            assertEquals(3, cancellations.get());
        }
    }

    @Test void recoversDuplicateOnlyWhenThePreviousOwnRequestWasActuallyCancelled() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        AtomicInteger deletes = new AtomicInteger();
        AtomicReference<String> firstId = new AtomicReference<>();
        server.createContext("/api/v1/internal/tasks/receive", exchange -> {
            if (exchange.getRequestMethod().equals("DELETE")) {
                int count = deletes.incrementAndGet();
                if (count == 2) assertTrue(exchange.getRequestURI().getPath().endsWith(firstId.get()));
                exchange.getResponseHeaders().add("X-Receive-Disposition", count == 2 ? "CANCELLED" : "NOT_FOUND");
                respond(exchange, 204, ""); return;
            }
            int count = posts.incrementAndGet();
            if (count == 1) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                firstId.set(body.split("\"")[3]);
                respond(exchange, 503, "");
            } else if (count == 2) respond(exchange, 409, "{\"code\":\"TASK_RECEIVE_DUPLICATE\"}");
            else respond(exchange, 204, "");
        });
        try (var receiver = receiver()) {
            assertNull(receiver.receive());
            assertEquals(3, posts.get());
            assertEquals(3, deletes.get());
        }
    }

    @Test void duplicateFromUnrelatedRequestOrRepeatedRaceIsNotRetriedForever() throws Exception {
        AtomicInteger posts = new AtomicInteger();
        AtomicInteger matchingDeletes = new AtomicInteger();
        AtomicBoolean matching = new AtomicBoolean();
        server.createContext("/api/v1/internal/tasks/receive", exchange -> {
            if (exchange.getRequestMethod().equals("DELETE")) {
                exchange.getResponseHeaders().add("X-Receive-Disposition", matchingDeletes.incrementAndGet() == 2 && matching.get() ? "CANCELLED" : "NOT_FOUND");
                respond(exchange, 204, ""); return;
            }
            if (posts.incrementAndGet() == 1) respond(exchange, 503, "");
            else respond(exchange, 409, "{\"code\":\"TASK_RECEIVE_DUPLICATE\"}");
        });
        for (boolean canRecover : new boolean[]{false, true}) {
            posts.set(0);
            matchingDeletes.set(0);
            matching.set(canRecover);
            try (var receiver = receiver()) {
                var failure = assertThrows(WorkerApiException.class, receiver::receive);
                assertEquals(409, failure.statusCode());
                assertEquals(canRecover ? 3 : 2, posts.get());
            }
        }
    }

    @Test void closeCancelsExactRequestAndInterruptsReceiveWhileRejectingConcurrentCalls() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        AtomicReference<String> requestedId = new AtomicReference<>();
        server.createContext("/api/v1/internal/tasks/receive", exchange -> {
            if (exchange.getRequestMethod().equals("DELETE")) {
                assertTrue(exchange.getRequestURI().getPath().endsWith(requestedId.get()));
                cancelled.countDown(); respond(exchange, 204, ""); return;
            }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requestedId.set(body.split("\"")[3]);
            waiting.countDown();
            try { cancelled.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            try { respond(exchange, 204, ""); } catch (IOException disconnected) { exchange.close(); }
        });
        var receiver = receiver();
        Future<ReceivedTask> future = executor.submit(receiver::receive);
        assertTrue(waiting.await(2, TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class, receiver::receive);
        receiver.close();
        assertTrue(cancelled.await(2, TimeUnit.SECONDS));
        assertThrows(ExecutionException.class, () -> future.get(3, TimeUnit.SECONDS));
    }

    @Test void parsesSecretFreeInputAndRejectsMalformedResponsesWithoutRetry() throws Exception {
        String good = "{\"taskId\":1,\"attemptId\":2,\"projectId\":3,\"frameNumber\":-1,\"executionRound\":1,"
                + "\"leaseExpiresAt\":\"2026-11-18T00:00:00Z\",\"blendFile\":\"scene.blend\",\"sceneName\":\"Scene\","
                + "\"renderEngine\":\"CYCLES\",\"device\":\"CPU\",\"inputFingerprint\":\"" + "a".repeat(64) + "\"}";
        AtomicReference<String> body = new AtomicReference<>(good);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/api/v1/internal/tasks/receive", exchange -> {
            if (exchange.getRequestMethod().equals("DELETE")) { respond(exchange, 204, ""); return; }
            requests.incrementAndGet(); respond(exchange, 200, body.get());
        });
        try (var receiver = receiver()) {
            assertEquals(-1, receiver.receive().frameNumber());
            for (String invalid : new String[]{"null", "{}", good.replace("\"taskId\":1", "\"taskId\":\"1\""),
                    good.replace("\"device\":\"CPU\"", "\"recoverySecret\":\"hidden\",\"device\":\"CPU\"")}) {
                body.set(invalid);
                assertThrows(IOException.class, receiver::receive);
            }
            assertEquals(5, requests.get());
        }
    }
}
