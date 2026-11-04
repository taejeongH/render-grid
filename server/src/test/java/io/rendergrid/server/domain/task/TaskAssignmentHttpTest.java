package io.rendergrid.server.domain.task;

import io.rendergrid.server.domain.task.service.AttemptQueryService;
import io.rendergrid.server.domain.task.service.TaskService;
import io.rendergrid.server.common.config.InternalApiAuthenticationFilter;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.task.controller.InternalTaskController;
import io.rendergrid.server.domain.task.controller.TaskController;
import io.rendergrid.server.domain.task.service.AttemptExecutionService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.worker.exception.WorkerErrorCode;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskAssignmentHttpTest {
    static ConfigurableApplicationContext context;
    static URI base;
    static TaskAssignmentService taskAssignmentService;

    @Configuration(proxyBeanMethods = false)
    @Profile("assignment-http-test")
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class, FlywayAutoConfiguration.class})
    @Import({InternalTaskController.class, TaskController.class, InternalApiAuthenticationFilter.class, GlobalExceptionHandler.class})
    static class HttpConfiguration {
        @Bean TaskService taskService() { return mock(TaskService.class); }
        @Bean AttemptQueryService attemptQueryService() { return mock(AttemptQueryService.class); }
        @Bean WorkerProperties workerProperties() { return new WorkerProperties("test-token", Duration.ofSeconds(60)); }
        @Bean AttemptExecutionService attemptExecutionService() { return mock(AttemptExecutionService.class); }
        @Bean TaskFailureService taskFailureService() { return mock(TaskFailureService.class); }
        @Bean TaskCancellationService taskCancellationService() { return mock(TaskCancellationService.class); }
        @Bean TaskAssignmentService taskAssignmentService() { return mock(TaskAssignmentService.class); }
    }

    @BeforeAll static void start() {
        context = new SpringApplicationBuilder(HttpConfiguration.class).profiles("assignment-http-test").web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("assignment-http", Map.of(
                        "server.address", "127.0.0.1", "server.port", "0")))).run();
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port"));
        taskAssignmentService = context.getBean(TaskAssignmentService.class);
    }

    @BeforeEach void resetService() {
        reset(taskAssignmentService, context.getBean(AttemptExecutionService.class),
                context.getBean(TaskFailureService.class), context.getBean(TaskCancellationService.class));
    }
    @AfterAll static void stop() { if (context != null) context.close(); }

    private static HttpResponse<String> post(HttpClient client, String path, String body, String workerId, boolean authenticated) throws Exception {
        var builder = HttpRequest.newBuilder(base.resolve("/api/v1/internal" + path));
        if (authenticated) builder.header("Authorization", "Bearer test-token");
        if (workerId != null) builder.header("X-Worker-Id", workerId);
        if (body != null) builder.header("Content-Type", "application/json");
        return client.send(builder.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test void authenticatesEveryExecutionReportAndPreservesUserCommandBoundary() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            for (String endpoint : List.of("execution", "log", "fail", "cancelled")) {
                boolean binary = endpoint.equals("log");
                String body = switch (endpoint) {
                    case "execution" -> "{\"durationMillis\":1,\"exitCode\":0}";
                    case "fail" -> "{\"failureReason\":\"RENDER_ERROR\"}";
                    default -> "";
                };
                for (boolean authenticated : List.of(false, true)) {
                    var builder = HttpRequest.newBuilder(base.resolve("/api/v1/internal/attempts/30/" + endpoint))
                            .header("X-Worker-Id", "1")
                            .header("Content-Type", binary ? "application/octet-stream" : "application/json");
                    if (authenticated) builder.header("Authorization", "Bearer test-token");
                    var response = client.send(builder.method(binary ? "PUT" : "POST",
                            HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(authenticated ? 204 : 401, response.statusCode(), endpoint);
                    if (!authenticated) {
                        assertTrue(response.body().contains("INTERNAL_API_UNAUTHORIZED"));
                        assertEquals("Bearer", response.headers().firstValue("WWW-Authenticate").orElseThrow());
                        verifyNoInteractions(context.getBean(AttemptExecutionService.class),
                                context.getBean(TaskFailureService.class), context.getBean(TaskCancellationService.class));
                    }
                    reset(context.getBean(AttemptExecutionService.class), context.getBean(TaskFailureService.class),
                            context.getBean(TaskCancellationService.class));
                }
            }
            for (String command : List.of("retry", "cancel")) {
                var response = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/10/" + command))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(202, response.statusCode(), command);
                assertEquals("", response.body());
            }
            verify(context.getBean(TaskFailureService.class)).retry(10);
            verify(context.getBean(TaskCancellationService.class)).cancel(10);
        }
    }

    @Test void returnsClaimPayloadOrEmpty204AndNotFound() throws Exception {
        when(taskAssignmentService.claim(1)).thenReturn(Optional.of(new ClaimTaskResponse(10, 20, Instant.parse("2026-11-02T00:01:00Z"),
                3, "scene.blend", "Scene", -1, "CYCLES", "CPU")));
        when(taskAssignmentService.claim(2)).thenReturn(Optional.empty());
        when(taskAssignmentService.claim(3)).thenThrow(new BusinessException(WorkerErrorCode.WORKER_NOT_FOUND));
        try (var client = HttpClient.newHttpClient()) {
            var response = post(client, "/tasks/claim", "{\"workerId\":1}", null, true);
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"attemptId\":20"));
            assertTrue(response.body().contains("\"renderEngine\":\"CYCLES\""));
            var empty = post(client, "/tasks/claim", "{\"workerId\":2}", null, true);
            assertEquals(204, empty.statusCode());
            assertEquals("", empty.body());
            var missing = post(client, "/tasks/claim", "{\"workerId\":3}", null, true);
            assertEquals(404, missing.statusCode());
            assertTrue(missing.body().contains("WORKER_NOT_FOUND"));
        }
    }

    @Test void rejectsMalformedClaimInputsAndUnauthenticatedRequests() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            for (String body : List.of("{}", "null", "[]", "{\"workerId\":null}", "{\"workerId\":0}", "{\"workerId\":-1}",
                    "{\"workerId\":\"1\"}", "{\"workerId\":1.2}", "{\"workerId\":true}", "{\"workerId\":9223372036854775808}")) {
                assertEquals(400, post(client, "/tasks/claim", body, null, true).statusCode(), body);
            }
            assertEquals(401, post(client, "/tasks/claim", "{\"workerId\":1}", null, false).statusCode());
            assertEquals(401, post(client, "/attempts/1/start", null, "1", false).statusCode());
            verifyNoInteractions(taskAssignmentService);
        }
    }

    @Test void validatesStartHeaderAndReturnsOwnershipConflict() throws Exception {
        doThrow(new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID)).when(taskAssignmentService).start(2, 1);
        try (var client = HttpClient.newHttpClient()) {
            assertEquals(204, post(client, "/attempts/1/start", null, "1", true).statusCode());
            var conflict = post(client, "/attempts/2/start", null, "1", true);
            assertEquals(409, conflict.statusCode());
            assertTrue(conflict.body().contains("TASK_OWNERSHIP_INVALID"));
            assertTrue(conflict.body().contains("현재 실행 소유권이 유효하지 않습니다."));
            assertEquals(400, post(client, "/attempts/1/start", null, null, true).statusCode());
            for (String workerId : List.of("0", "-1", "1.0", "abc", "9223372036854775808")) {
                assertEquals(400, post(client, "/attempts/1/start", null, workerId, true).statusCode(), workerId);
            }
            assertEquals(400, post(client, "/attempts/0/start", null, "1", true).statusCode());
        }
    }
}
