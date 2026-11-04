package io.rendergrid.server.domain.job;

import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import io.rendergrid.server.common.config.PaginationConfiguration;
import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.job.controller.JobController;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.task.controller.TaskController;
import io.rendergrid.server.domain.task.service.TaskService;
import io.rendergrid.server.domain.task.service.AttemptQueryService;
import java.net.URI;
import java.net.http.*;
import java.util.List;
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
import org.springframework.data.domain.Pageable;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class JobHttpTest {
    private static ConfigurableApplicationContext context;
    private static URI base;

    @Configuration(proxyBeanMethods = false)
    @Profile("job-http-test")
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class, FlywayAutoConfiguration.class})
    @Import({JobController.class, TaskController.class, PaginationConfiguration.class, GlobalExceptionHandler.class})
    static class HttpConfiguration {
        @Bean
        JobService jobService() {
            JobService jobService = mock(JobService.class);
            when(jobService.getJobs(any())).thenAnswer(invocation -> {
                Pageable pageable = invocation.getArgument(0);
                return new PageResponse<>(List.of(), pageable.getPageNumber(), pageable.getPageSize(), 0, 0);
            });
            return jobService;
        }

        @Bean TaskFailureService taskFailureService() { return mock(TaskFailureService.class); }
        @Bean TaskCancellationService taskCancellationService() { return mock(TaskCancellationService.class); }

        @Bean
        AttemptQueryService attemptQueryService() { return mock(AttemptQueryService.class); }

        @Bean
        TaskService taskService() {
            TaskService taskService = mock(TaskService.class);
            when(taskService.getTasks(eq(10L), any())).thenAnswer(invocation -> {
                Pageable pageable = invocation.getArgument(1);
                return new PageResponse<>(List.of(), pageable.getPageNumber(), pageable.getPageSize(), 0, 0);
            });
            return taskService;
        }
    }

    @BeforeAll
    static void start() {
        context = new SpringApplicationBuilder(HttpConfiguration.class).profiles("job-http-test").web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("job-http", Map.of(
                        "server.address", "127.0.0.1", "server.port", "0")))).run();
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port"));
    }

    @AfterAll
    static void stop() { if (context != null) context.close(); }

    @Test
    void routesExistingTaskUrlToTaskService() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/10/tasks?page=1&size=2")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"page\":1"));
            assertTrue(response.body().contains("\"size\":2"));
            verify(context.getBean(TaskService.class)).getTasks(eq(10L), argThat(pageable -> pageable.getPageNumber() == 1 && pageable.getPageSize() == 2));
        }
    }

    @Test
    void registersStrictPageableResolverInRealApplication() throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            for (String query : List.of("?page=-1", "?size=101", "?page=x", "?size=0", "?page=0&page=1")) {
                var response = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs" + query)).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(400, response.statusCode(), query);
                assertTrue(response.body().contains("INVALID_REQUEST"));
            }
            var response = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs?page=3&size=7")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"page\":3"));
            assertTrue(response.body().contains("\"size\":7"));
            var defaults = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, defaults.statusCode());
            assertTrue(defaults.body().contains("\"size\":20"));
        }
    }
}
