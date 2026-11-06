package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class WorkerHeartbeatTest {
    @TempDir Path directory;
    HttpServer server;
    ExecutorService serverExecutor;
    URI serverUrl;
    AtomicLong workerIds = new AtomicLong();
    BlockingQueue<String> bodies = new LinkedBlockingQueue<>();
    AtomicReference<String> heartbeatResponse = new AtomicReference<>("{\"renewedLeases\":[],\"rejectedAttemptIds\":[],\"cancelAttemptIds\":[]}");
    AtomicInteger nextStatus = new AtomicInteger(200);
    AtomicInteger authenticationFailures = new AtomicInteger();

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.createContext("/api/v1/internal/", exchange -> {
            if (!"Bearer test-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) { authenticationFailures.incrementAndGet(); }
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean register = exchange.getRequestURI().getPath().endsWith("/register");
            int status = register ? 201 : nextStatus.getAndSet(200);
            String result = register ? "{\"workerId\":" + workerIds.incrementAndGet() + "}" : heartbeatResponse.get();
            byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
            if (!register) { bodies.add(body); }
        });
        server.start();
        serverUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }
    @AfterEach void stop() { server.stop(0); serverExecutor.shutdownNow(); }

    WorkerConfiguration configuration(String name) {
        return new WorkerConfiguration(name, serverUrl, directory.resolve(name), "blender", "test-token", Duration.ofMillis(30));
    }

    @Test void startupRecoveryReportsZeroThenPublishesLatestSlotAndReconnectsOnlyOnTransition() throws Exception {
        try (var client = new WorkerApiClient(configuration("recovery")); var slot = new WorkerExecutionSlot()) {
            slot.recoveryPending(true);
            try (var heartbeat = new WorkerHeartbeat(client, slot, 1, Duration.ofDays(1))) {
                assertTrue(bodies.poll(5, TimeUnit.SECONDS).contains("\"availableSlots\":0"));
                // 서버 수신과 클라이언트 응답 처리는 별개이므로 직렬 보고 완료 뒤 세대를 읽는다.
                heartbeat.reportBeforeClaim();
                assertTrue(bodies.poll(5, TimeUnit.SECONDS).contains("\"availableSlots\":0"));
                long generation = heartbeat.connectionGeneration();
                slot.recoveryPending(false);
                heartbeat.reportBeforeClaim();
                assertTrue(bodies.poll(5, TimeUnit.SECONDS).contains("\"availableSlots\":1"));
                assertEquals(generation, heartbeat.connectionGeneration());
                nextStatus.set(503);
                assertThrows(IOException.class, heartbeat::reportBeforeClaim);
                assertNotNull(bodies.poll(5, TimeUnit.SECONDS));
                heartbeat.reportBeforeClaim();
                assertNotNull(bodies.poll(5, TimeUnit.SECONDS));
                assertEquals(generation + 1, heartbeat.connectionGeneration());
            }
        }
    }

    @Test void explicitSlotReportPropagatesFailureAndReportsReleasedSlot() throws Exception {
        try (var client = new WorkerApiClient(configuration("slot")); var slot = new WorkerExecutionSlot();
             var heartbeat = new WorkerHeartbeat(client, slot, 1, Duration.ofDays(1))) {
            assertNotNull(bodies.poll(5, TimeUnit.SECONDS));
            nextStatus.set(503);
            assertThrows(IOException.class, heartbeat::reportBeforeClaim);
            assertNotNull(bodies.poll(5, TimeUnit.SECONDS));
            var release = new CountDownLatch(1);
            var completed = slot.submit(101, new WorkerExecutionSlot.Execution() {
                public void run() throws Exception { release.await(); }
                public void cancel() { release.countDown(); }
            }).toCompletableFuture();
            heartbeat.reportBeforeClaim();
            assertTrue(bodies.poll(5, TimeUnit.SECONDS).contains("\"availableSlots\":0"));
            release.countDown();
            completed.get(5, TimeUnit.SECONDS);
            heartbeat.reportBeforeClaim();
            assertTrue(bodies.poll(5, TimeUnit.SECONDS).contains("\"availableSlots\":1"));
        }
    }

    @Test void registersIndependentIdsAndReportsIdleSlotWithoutLeakingToken() throws Exception {
        try (var one = new WorkerApiClient(configuration("one")); var two = new WorkerApiClient(configuration("two"));
             var slot = new WorkerExecutionSlot()) {
            assertNotEquals(one.register(4, 1000L), two.register(4, 1000L));
            try (var heartbeat = new WorkerHeartbeat(one, slot, 1, Duration.ofMillis(30))) {
                String body = bodies.poll(5, TimeUnit.SECONDS);
                assertNotNull(body);
                var json = JsonMapper.builder().build().readTree(body);
                assertEquals(1, json.get("availableSlots").intValue());
                assertEquals(0, json.get("activeAttemptIds").size());
                assertFalse(body.contains("test-token"));
            }
            assertEquals(0, authenticationFailures.get());
            assertFalse(configuration("one").toString().contains("test-token"));
        }
    }

    @Test void heartbeatsContinueDuringExecutionAndCancellationKeepsSlotUntilExecutionStops() throws Exception {
        for (String command : List.of("cancelAttemptIds", "rejectedAttemptIds")) {
            bodies.clear();
            heartbeatResponse.set("{\"renewedLeases\":[],\"rejectedAttemptIds\":[],\"cancelAttemptIds\":[]}");
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch cancelled = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger cancelCount = new AtomicInteger();
            try (var client = new WorkerApiClient(configuration(command)); var slot = new WorkerExecutionSlot()) {
                WorkerExecutionSlot.Execution execution = new WorkerExecutionSlot.Execution() {
                    public void run() throws Exception { started.countDown(); if (!release.await(5, TimeUnit.SECONDS)) { throw new TimeoutException("실행 종료 신호를 받지 못했습니다."); } }
                    public void cancel() { cancelCount.incrementAndGet(); cancelled.countDown(); }
                };
                var completion = slot.submit(101, execution).toCompletableFuture();
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> slot.submit(102, execution));
                try (var heartbeat = new WorkerHeartbeat(client, slot, 1, Duration.ofMillis(30))) {
                    for (int i = 0; i < 3; i++) {
                        String body = bodies.poll(5, TimeUnit.SECONDS);
                        assertNotNull(body);
                        assertTrue(body.contains("\"availableSlots\":0"));
                        assertTrue(body.contains("\"activeAttemptIds\":[101]"));
                    }
                    heartbeatResponse.set("{\"renewedLeases\":[],\"rejectedAttemptIds\":"
                            + (command.equals("rejectedAttemptIds") ? "[101]" : "[]") + ",\"cancelAttemptIds\":"
                            + (command.equals("cancelAttemptIds") ? "[101]" : "[]") + "}");
                    assertTrue(cancelled.await(5, TimeUnit.SECONDS));
                    assertEquals(List.of(101L), slot.activeAttemptIds());
                    slot.cancel(101);
                    assertEquals(1, cancelCount.get());
                    assertThrows(IllegalStateException.class, () -> slot.submit(102, execution));
                    release.countDown();
                    completion.get(5, TimeUnit.SECONDS);
                    assertTrue(slot.activeAttemptIds().isEmpty());
                } finally { release.countDown(); }
            }
        }
    }

    @Test void retriesAfterHttpFailureAndExposesExecutionFailureWithoutLosingSlot() throws Exception {
        nextStatus.set(503);
        try (var client = new WorkerApiClient(configuration("one")); var slot = new WorkerExecutionSlot()) {
            try (var heartbeat = new WorkerHeartbeat(client, slot, 1, Duration.ofMillis(30))) {
                assertNotNull(bodies.poll(5, TimeUnit.SECONDS));
                assertNotNull(bodies.poll(5, TimeUnit.SECONDS));
            }
            var failure = new IllegalStateException("렌더링 실행 실패");
            var completion = slot.submit(1, new WorkerExecutionSlot.Execution() {
                public void run() { throw failure; }
                public void cancel() {}
            }).toCompletableFuture();
            assertSame(failure, assertThrows(ExecutionException.class, () -> completion.get(5, TimeUnit.SECONDS)).getCause());
            assertTrue(slot.activeAttemptIds().isEmpty());
        }
    }

    @Test void cancellationConfirmationRunsAfterExecutionStopsIncludingLateCommands() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch confirmed = new CountDownLatch(1);
        try (var slot = new WorkerExecutionSlot()) {
            var completion = slot.submit(101, new WorkerExecutionSlot.Execution() {
                public void run() throws Exception {
                    started.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    stopped.countDown();
                    throw new IllegalStateException("중단된 실행");
                }
                public void cancel() { release.countDown(); }
                public void confirmCancellation() { assertEquals(0, stopped.getCount()); confirmed.countDown(); }
            }).toCompletableFuture();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            slot.cancelAndConfirm(101);
            assertThrows(ExecutionException.class, () -> completion.get(5, TimeUnit.SECONDS));
            assertTrue(confirmed.await(5, TimeUnit.SECONDS));
        } finally { release.countDown(); }
        CountDownLatch lateConfirmed = new CountDownLatch(1);
        try (var slot = new WorkerExecutionSlot()) {
            slot.submit(102, new WorkerExecutionSlot.Execution() {
                public void run() {}
                public void cancel() { fail("종료된 실행은 다시 중단하지 않습니다."); }
                public void confirmCancellation() { lateConfirmed.countDown(); }
            }).toCompletableFuture().get(5, TimeUnit.SECONDS);
            slot.cancelAndConfirm(999);
            slot.cancelAndConfirm(102);
            assertTrue(lateConfirmed.await(5, TimeUnit.SECONDS));
        }
    }

    @Test void requiresAuthenticationAndValidInterval() {
        var env = new HashMap<>(Map.of("WORKER_NAME", "one", "WORKER_WORK_DIRECTORY", directory.toString()));
        assertThrows(IllegalArgumentException.class, () -> WorkerConfiguration.fromEnvironment(env));
        env.put("INTERNAL_API_TOKEN", "test-token");
        assertEquals(Duration.ofSeconds(10), WorkerConfiguration.fromEnvironment(env).heartbeatInterval());
        for (String value : List.of("0", "-1", "abc", "31536001")) {
            env.put("WORKER_HEARTBEAT_INTERVAL_SECONDS", value);
            assertThrows(IllegalArgumentException.class, () -> WorkerConfiguration.fromEnvironment(env));
        }
    }

    @Test void closesExecutorAndPreservesCancellationFailure() throws Exception {
        var slot = new WorkerExecutionSlot();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var failure = new IllegalStateException("실행 취소 처리 실패");
        var completion = slot.submit(1, new WorkerExecutionSlot.Execution() {
            public void run() throws Exception { started.countDown(); if (!release.await(5, TimeUnit.SECONDS)) { throw new TimeoutException("실행 종료 신호를 받지 못했습니다."); } }
            public void cancel() { release.countDown(); throw failure; }
        }).toCompletableFuture();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertSame(failure, assertThrows(IllegalStateException.class, slot::close));
        completion.get(5, TimeUnit.SECONDS);
        assertTrue(slot.activeAttemptIds().isEmpty());
        slot.close();
    }
}
