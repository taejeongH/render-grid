package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.config.InternalApiAuthenticationFilter;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.task.controller.InternalTaskReceiveController;
import io.rendergrid.server.domain.task.controller.InternalTaskReceiptController;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.service.TaskReceiveEligibilityService;
import io.rendergrid.server.domain.task.service.TaskReceiveService;
import io.rendergrid.server.domain.task.service.TaskDeliveryService;
import io.rendergrid.server.domain.worker.exception.WorkerErrorCode;
import java.net.URI;
import io.rendergrid.server.common.config.SchedulingProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskReceiveHttpTest {
    static ConfigurableApplicationContext context;
    static URI base;
    static TaskReceiveService taskReceiveService;
    static TaskReceiveEligibilityService taskReceiveEligibilityService;

    @EnableConfigurationProperties(SchedulingProperties.class)
    @Configuration(proxyBeanMethods = false)
    @Profile("receive-http-test")
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class, FlywayAutoConfiguration.class})
    @Import({InternalTaskReceiveController.class, InternalTaskReceiptController.class, TaskReceiveService.class, InternalApiAuthenticationFilter.class, GlobalExceptionHandler.class})
    static class HttpConfiguration {
        @Bean TaskDeliveryService taskDeliveryService() { return mock(TaskDeliveryService.class); }
        @Bean WorkerProperties workerProperties() { return new WorkerProperties("test-token", Duration.ofSeconds(60)); }
        @Bean TaskReceiveEligibilityService taskReceiveEligibilityService() { return mock(TaskReceiveEligibilityService.class); }
    }

    @BeforeAll static void start() {
        context = new SpringApplicationBuilder(HttpConfiguration.class).profiles("receive-http-test").web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("receive-http", Map.of(
                        "server.address", "127.0.0.1", "server.port", "0", "rendergrid.scheduler.assignment-mode", "CENTRAL_LONG_POLL", "server.tomcat.threads.max", "2",
                        "rendergrid.worker.test-long-poll-enabled", "true")))).run();
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port"));
        taskReceiveService = context.getBean(TaskReceiveService.class);
        taskReceiveEligibilityService = context.getBean(TaskReceiveEligibilityService.class);
    }

    @BeforeEach void resetService() { reset(taskReceiveEligibilityService, context.getBean(TaskDeliveryService.class)); }
    @AfterAll static void stop() { if (context != null) context.close(); }

    private HttpRequest receive(long workerId, UUID id) {
        return HttpRequest.newBuilder(base.resolve("/api/v1/internal/tasks/receive"))
                .timeout(Duration.ofSeconds(35)).header("Authorization", "Bearer test-token")
                .header("X-Worker-Id", Long.toString(workerId)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"requestId\":\"" + id + "\"}")).build();
    }

    private HttpResponse<String> cancel(HttpClient client, long workerId, UUID id) throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve("/api/v1/internal/tasks/receive/" + id))
                .timeout(Duration.ofSeconds(3)).header("Authorization", "Bearer test-token")
                .header("X-Worker-Id", Long.toString(workerId)).DELETE().build(), HttpResponse.BodyHandlers.ofString());
    }

    private ReceiveTaskResponse offer() {
        return new ReceiveTaskResponse(1, 2, Instant.now().plusSeconds(60), 3, "scene.blend", "Scene", 1,
                "CYCLES", "CPU", "a".repeat(64), 1);
    }

    @Test void receiptUsesRealHttpValidationAndNeverReturnsCredentials() throws Exception {
        String fingerprint = "a".repeat(64);
        try (var client = HttpClient.newHttpClient()) {
            for (String body : new String[]{"null", "[]", "{}", "{\"inputFingerprint\":\"a\",\"executionRound\":1}",
                    "{\"inputFingerprint\":\"" + fingerprint + "\",\"executionRound\":\"1\"}",
                    "{\"inputFingerprint\":\"" + fingerprint + "\",\"executionRound\":1.1}"}) {
                var request = HttpRequest.newBuilder(base.resolve("/api/v1/internal/attempts/2/received"))
                        .header("Authorization", "Bearer test-token").header("X-Worker-Id", "1")
                        .header("X-Recovery-Secret", "s".repeat(43)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build();
                assertEquals(400, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), body);
            }
            verifyNoInteractions(context.getBean(TaskDeliveryService.class));
            var request = HttpRequest.newBuilder(base.resolve("/api/v1/internal/attempts/2/received"))
                    .header("Authorization", "Bearer test-token").header("X-Worker-Id", "1")
                    .header("X-Recovery-Secret", "s".repeat(43)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"inputFingerprint\":\"" + fingerprint + "\",\"executionRound\":1}")).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, response.statusCode()); assertTrue(response.body().isEmpty());
            verify(context.getBean(TaskDeliveryService.class)).confirm(eq(2L), eq(1L), eq("s".repeat(43)), any());
        }
    }

    @Test void realThirtySecondTimeoutReturns204BeforeClientDeadlineAndAllowsReconnect() throws Exception {
        UUID id = UUID.randomUUID();
        try (var client = HttpClient.newHttpClient()) {
            long started = System.nanoTime();
            var response = client.send(receive(1, id), HttpResponse.BodyHandlers.ofString());
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertEquals(204, response.statusCode());
            assertTrue(elapsed >= 29_000 && elapsed < 35_000, "대기 경과: " + elapsed);
            UUID next = UUID.randomUUID();
            var waiting = client.sendAsync(receive(1, next), HttpResponse.BodyHandlers.ofString());
            verify(taskReceiveEligibilityService, timeout(3000).times(2)).requireReady(1);
            awaitDelivery(1, next);
            assertEquals(200, waiting.get(3, TimeUnit.SECONDS).statusCode());
        }
    }

    @Test void duplicateCancellationAndStaleGenerationCannotStealNewRequest() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            UUID first = UUID.randomUUID();
            var waiting = client.sendAsync(receive(2, first), HttpResponse.BodyHandlers.ofString());
            awaitWaiting(2);
            HttpResponse<String> duplicate = client.send(receive(2, UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, duplicate.statusCode());
            assertTrue(duplicate.body().contains("TASK_RECEIVE_DUPLICATE"));
            assertFalse(taskReceiveService.deliver(2, UUID.randomUUID(), offer()));
            assertEquals(204, cancel(client, 2, first).statusCode());
            assertEquals(204, waiting.get(3, TimeUnit.SECONDS).statusCode());
            UUID next = UUID.randomUUID();
            var reconnected = client.sendAsync(receive(2, next), HttpResponse.BodyHandlers.ofString());
            var staleCancellation = cancel(client, 2, first);
            assertEquals(204, staleCancellation.statusCode());
            assertEquals("NOT_FOUND", staleCancellation.headers().firstValue("X-Receive-Disposition").orElseThrow());
            awaitDelivery(2, next);
            var response = reconnected.get(3, TimeUnit.SECONDS);
            assertEquals(200, response.statusCode());
            assertFalse(response.body().contains("recoverySecret"));
            assertTrue(response.body().contains("inputFingerprint"));
        }
    }

    @Test void deleteDuringEligibilityPreventsLateRegistrationAndAllowsNextRequest() throws Exception {
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(call -> {
            checking.countDown();
            if (!resume.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("준비 상태 조회 재개 실패");
            return null;
        }).doNothing().when(taskReceiveEligibilityService).requireReady(50);
        UUID first = UUID.randomUUID();
        UUID next = UUID.randomUUID();
        try (var client = HttpClient.newHttpClient()) {
            var oldRequest = client.sendAsync(receive(50, first), HttpResponse.BodyHandlers.ofString());
            try {
                assertTrue(checking.await(3, TimeUnit.SECONDS));
                assertFalse(taskReceiveService.deliver(50, first, offer()));
                var cancellation = cancel(client, 50, first);
                assertEquals(204, cancellation.statusCode());
                assertEquals("CANCELLED", cancellation.headers().firstValue("X-Receive-Disposition").orElseThrow());
                var newRequest = client.sendAsync(receive(50, next), HttpResponse.BodyHandlers.ofString());
                awaitDelivery(50, next);
                assertEquals(200, newRequest.get(3, TimeUnit.SECONDS).statusCode());
                resume.countDown();
                assertEquals(204, oldRequest.get(2, TimeUnit.SECONDS).statusCode());
                assertFalse(taskReceiveService.deliver(50, first, offer()));
            } finally {
                resume.countDown();
                cancel(client, 50, first);
                cancel(client, 50, next);
            }
        }
    }

    @Test void moreWaitersThanServletThreadsDoNotBlockOtherRequestsOrHoldTransactions() throws Exception {
        doAnswer(call -> { assertFalse(TransactionSynchronizationManager.isActualTransactionActive()); return null; })
                .when(taskReceiveEligibilityService).requireReady(anyLong());
        try (var client = HttpClient.newHttpClient()) {
            UUID[] ids = new UUID[6];
            var waiting = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            for (int i = 0; i < ids.length; i++) {
                ids[i] = UUID.randomUUID();
                waiting.add(client.sendAsync(receive(10 + i, ids[i]), HttpResponse.BodyHandlers.ofString()));
            }
            verify(taskReceiveEligibilityService, timeout(3000).times(6)).requireReady(anyLong());
            for (int i = 0; i < ids.length; i++) {
                awaitWaiting(10 + i);
                assertEquals(204, cancel(client, 10 + i, ids[i]).statusCode());
                assertEquals(204, waiting.get(i).get(3, TimeUnit.SECONDS).statusCode());
            }
        }
    }

    @Test void authenticatesAndValidatesRequestsAndReturnsReadinessErrors() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var unauthenticated = HttpRequest.newBuilder(base.resolve("/api/v1/internal/tasks/receive"))
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            assertEquals(401, client.send(unauthenticated, HttpResponse.BodyHandlers.ofString()).statusCode());
            for (String body : new String[]{"{}", "null", "[]", "{\"requestId\":1}", "{\"requestId\":\"1-1-1-1-1\"}"}) {
                var malformed = HttpRequest.newBuilder(base.resolve("/api/v1/internal/tasks/receive"))
                        .header("Authorization", "Bearer test-token").header("X-Worker-Id", "1")
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
                assertEquals(400, client.send(malformed, HttpResponse.BodyHandlers.ofString()).statusCode(), body);
            }
            doThrow(new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND)).when(taskReceiveEligibilityService).requireReady(99);
            assertEquals(404, client.send(receive(99, UUID.randomUUID()), HttpResponse.BodyHandlers.ofString()).statusCode());
            doThrow(new BusinessException(TaskErrorCode.TASK_RECEIVE_NOT_READY)).when(taskReceiveEligibilityService).requireReady(98);
            assertEquals(409, client.send(receive(98, UUID.randomUUID()), HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    @Test void disconnectedSocketIsEventuallyRemovedAndDefaultTransportIsDisabled() throws Exception {
        try (var shortContext = openWith("true", "300ms"); var client = HttpClient.newHttpClient()) {
            URI uri = URI.create("http://127.0.0.1:" + shortContext.getEnvironment().getProperty("local.server.port")
                    + "/api/v1/internal/tasks/receive");
            UUID id = UUID.randomUUID();
            var request = HttpRequest.newBuilder(receive(40, id), (name, value) -> true).uri(uri).build();
            var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var service = shortContext.getBean(TaskReceiveService.class);
            var requests = (Map<?, ?>) ReflectionTestUtils.getField(service, "waitingRequests");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!requests.containsKey(40L)) {
                if (System.nanoTime() >= deadline) fail("요청 등록 실패");
                Thread.sleep(5);
            }
            future.cancel(true);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (requests.containsKey(40L)) {
                if (System.nanoTime() >= deadline) fail("끊긴 요청 정리 실패");
                Thread.sleep(5);
            }
            UUID next = UUID.randomUUID();
            var nextRequest = HttpRequest.newBuilder(receive(40, next), (name, value) -> true).uri(uri).build();
            var reconnected = client.sendAsync(nextRequest, HttpResponse.BodyHandlers.ofString());
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!service.deliver(40, next, offer())) {
                if (System.nanoTime() >= deadline) fail("재연결 실패");
                Thread.sleep(5);
            }
            assertEquals(200, reconnected.get(3, TimeUnit.SECONDS).statusCode());
        }
        try (var disabledContext = openWith("false", "30s"); var client = HttpClient.newHttpClient()) {
            URI uri = URI.create("http://127.0.0.1:" + disabledContext.getEnvironment().getProperty("local.server.port")
                    + "/api/v1/internal/tasks/receive");
            var request = HttpRequest.newBuilder(receive(41, UUID.randomUUID()), (name, value) -> true).uri(uri).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(409, response.statusCode());
            assertTrue(response.body().contains("TASK_RECEIVE_DISABLED"));
            verifyNoInteractions(disabledContext.getBean(TaskReceiveEligibilityService.class));
        }
    }

    private ConfigurableApplicationContext openWith(String enabled, String timeout) {
        return new SpringApplicationBuilder(HttpConfiguration.class).profiles("receive-http-test").web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("receive-short", Map.of(
                        "server.address", "127.0.0.1", "server.port", "0", "rendergrid.scheduler.assignment-mode", "CENTRAL_LONG_POLL", "rendergrid.worker.test-long-poll-enabled", enabled,
                        "rendergrid.worker.receive-timeout", timeout)))).run();
    }

    private void awaitDelivery(long workerId, UUID id) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!taskReceiveService.deliver(workerId, id, offer())) {
            if (System.nanoTime() >= deadline) fail("대기 요청을 등록하지 못했습니다.");
            Thread.sleep(10);
        }
    }

    private void awaitWaiting(long workerId) throws Exception {
        var requests = (Map<?, ?>) ReflectionTestUtils.getField(taskReceiveService, "waitingRequests");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!requests.containsKey(workerId)) {
            if (System.nanoTime() >= deadline) fail("대기 요청을 등록하지 못했습니다.");
            Thread.sleep(10);
        }
    }
}
