package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.InternalApiAuthenticationFilter;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.ResultCandidateController;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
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

class ResultCandidateHttpTest {
    static ConfigurableApplicationContext context;
    static URI base;
    static ResultCandidateService resultCandidateService;
    static final String BODY = "{\"inputFingerprint\":\"" + "a".repeat(64)
            + "\",\"executionRound\":1,\"fileFormat\":\"PNG\",\"fileSize\":3,\"sha256\":\"" + "b".repeat(64) + "\"}";

    @Configuration(proxyBeanMethods = false)
    @Profile("candidate-http-test")
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class, FlywayAutoConfiguration.class})
    @Import({ResultCandidateController.class, InternalApiAuthenticationFilter.class, GlobalExceptionHandler.class})
    static class HttpConfiguration {
        @Bean WorkerProperties workerProperties() { return new WorkerProperties("test-token", Duration.ofSeconds(60)); }
        @Bean ResultCandidateService resultCandidateService() { return mock(ResultCandidateService.class); }
    }

    @BeforeAll static void start() {
        context = new SpringApplicationBuilder(HttpConfiguration.class).profiles("candidate-http-test").web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("candidate-http",
                        Map.of("server.address", "127.0.0.1", "server.port", "0")))).run();
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port"));
        resultCandidateService = context.getBean(ResultCandidateService.class);
    }
    @BeforeEach void resetService() { reset(resultCandidateService); }
    @AfterAll static void stop() { if (context != null) context.close(); }

    private HttpResponse<String> send(String action, String body, boolean authenticated, boolean recoveryHeader) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve("/api/v1/internal/attempts/1/candidate/" + action))
                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json");
        if (authenticated) request.header("Authorization", "Bearer test-token");
        if (recoveryHeader) request.header("X-Recovery-Secret", "private-secret");
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test void requiresBothInternalAuthenticationAndRecoveryHeader() throws Exception {
        assertEquals(401, send("check", BODY, false, true).statusCode());
        assertEquals(400, send("check", BODY, true, false).statusCode());
        verifyNoInteractions(resultCandidateService);
    }

    @Test void malformedMetadataIsRejectedBeforeCallingService() throws Exception {
        assertEquals(400, send("check", "{\"fileSize\":-1}", true, true).statusCode());
        verifyNoInteractions(resultCandidateService);
    }

    @Test void returnsDispositionWithoutSecretAndAllowsIndependentStopReport() throws Exception {
        when(resultCandidateService.check(eq(1L), eq("private-secret"), any())).thenReturn(new ResultCandidateService.Decision("UPLOAD"));
        var response = send("check", BODY, true, true);
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("UPLOAD"));
        assertFalse(response.body().contains("private-secret"));
        assertEquals(204, send("stopped", "", true, true).statusCode());
        verify(resultCandidateService).confirmStopped(1L, "private-secret", null);
    }

    @Test void ownershipRejectionUsesCommonErrorWithoutRecoveryCredential() throws Exception {
        when(resultCandidateService.check(eq(1L), anyString(), any())).thenThrow(new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID));
        var response = send("check", BODY, true, true);
        assertEquals(409, response.statusCode());
        assertTrue(response.body().contains("TASK_OWNERSHIP_INVALID"));
        assertFalse(response.body().contains("private-secret"));
    }
}
