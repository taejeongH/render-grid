package io.rendergrid.server.domain.worker;

import io.rendergrid.server.common.config.*;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.worker.controller.WorkerController;
import io.rendergrid.server.domain.worker.dto.*;
import io.rendergrid.server.domain.worker.service.WorkerService;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class WorkerHttpTest {
    static ConfigurableApplicationContext context;
    static URI base;
    @Configuration(proxyBeanMethods = false)
    @Profile("worker-http-test")
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class, FlywayAutoConfiguration.class})
    @Import({WorkerController.class, InternalApiAuthenticationFilter.class, GlobalExceptionHandler.class})
    static class HttpConfiguration {
        @Bean WorkerProperties workerProperties() { return new WorkerProperties("test-token", Duration.ofSeconds(60)); }
        @Bean WorkerService workerService() {
            WorkerService workerService = mock(WorkerService.class);
            AtomicLong id = new AtomicLong();
            when(workerService.register(any())).thenAnswer(invocation -> id.incrementAndGet());
            when(workerService.getWorkers()).thenReturn(List.of());
            when(workerService.heartbeat(anyLong(), any())).thenReturn(new HeartbeatResponse(List.of(), List.of(), List.of()));
            return workerService;
        }
    }

    @BeforeAll static void start() {
        context = new SpringApplicationBuilder(HttpConfiguration.class).profiles("worker-http-test").web(WebApplicationType.SERVLET)
                .properties("server.address=127.0.0.1", "server.port=0").run();
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port"));
    }
    @AfterAll static void stop() { if (context != null) context.close(); }

    static HttpResponse<String> post(HttpClient client, String path, String json, String token) throws Exception {
        var builder = HttpRequest.newBuilder(base.resolve(path)).header("Content-Type", "application/json");
        if (token != null) { builder.header("Authorization", token); }
        return client.send(builder.POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void protectsAllInternalPathsButLeavesWorkerQueryAccessible() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            for (String path : List.of("/api/v1/internal/workers/register", "/api/v1/internal/workers/1/heartbeat", "/api/v1/internal/tasks/claim",
                    "/api/v1/internal;v=1/workers/register", "/api/v1/%69nternal/workers/register")) {
                for (String token : Arrays.asList(null, "Bearer wrong", "Basic test-token")) {
                    var response = post(client, path, "{}", token);
                    assertEquals(401, response.statusCode());
                    assertEquals("Bearer", response.headers().firstValue("WWW-Authenticate").orElseThrow());
                    assertTrue(response.body().contains("INTERNAL_API_UNAUTHORIZED"));
                    assertFalse(response.body().contains("test-token"));
                }
            }
            assertEquals(200, client.send(HttpRequest.newBuilder(base.resolve("/api/v1/workers")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    @Test void registersTwoWorkersAndAcceptsEmptyHeartbeatAndRejectsMalformedInputs() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var first = post(client, "/api/v1/internal/workers/register", "{\"name\":\"one\"}", "Bearer test-token");
            var second = post(client, "/api/v1/internal/workers/register", "{\"name\":\"two\"}", "Bearer test-token");
            assertEquals(201, first.statusCode());
            assertEquals(201, second.statusCode());
            assertNotEquals(first.body(), second.body());
            assertTrue(first.headers().firstValue("Location").orElseThrow().startsWith("/api/v1/workers/"));
            var response = post(client, "/api/v1/internal/workers/1/heartbeat", "{\"availableSlots\":1,\"activeAttemptIds\":[]}", "Bearer test-token");
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"renewedLeases\":[]"));
            for (String json : List.of("{}", "{\"availableSlots\":\"1\",\"activeAttemptIds\":[]}",
                    "{\"availableSlots\":1.2,\"activeAttemptIds\":[]}", "{\"availableSlots\":0,\"activeAttemptIds\":[1,2]}",
                    "{\"availableSlots\":0,\"activeAttemptIds\":[\"1\"]}", "{\"availableSlots\":0,\"activeAttemptIds\":[],\"memoryAvailableBytes\":1.5}")) {
                assertEquals(400, post(client, "/api/v1/internal/workers/1/heartbeat", json, "Bearer test-token").statusCode(), json);
            }
            assertEquals(400, post(client, "/api/v1/internal/workers/register", "{\"name\":1}", "Bearer test-token").statusCode());
        }
    }

    @Test void validatesConfigurationAndRedactsSecret() {
        assertThrows(IllegalArgumentException.class, () -> new WorkerProperties("", Duration.ofSeconds(60)));
        assertThrows(IllegalArgumentException.class, () -> new WorkerProperties("test-token", Duration.ZERO));
        assertFalse(new WorkerProperties("test-token", Duration.ofSeconds(60)).toString().contains("test-token"));
    }
}
