package io.rendergrid.server.domain.project;

import io.rendergrid.server.common.config.ProjectUploadConfiguration;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.project.controller.ProjectController;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectService;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.domain.project.service.ProjectStorage;
import java.io.ByteArrayOutputStream;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.env.MapPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProjectHttpTest {
    @TempDir static Path directory;
    static ConfigurableApplicationContext context;
    static URI base;
    static final Map<Long, Project> projects = new ConcurrentHashMap<>();

    @Configuration(proxyBeanMethods = false)
    @Profile("project-http-test")
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            FlywayAutoConfiguration.class})
    @EnableConfigurationProperties(RenderGridProperties.class)
    @Import({ProjectUploadConfiguration.class, ProjectStorage.class, ProjectService.class,
            ProjectController.class, GlobalExceptionHandler.class})
    static class HttpConfiguration {
        @Bean ProjectDeletionService projectDeletionService() { return mock(ProjectDeletionService.class); }
        @Bean
        ProjectRepository repository() throws Exception {
            var repository = mock(ProjectRepository.class);
            var ids = new AtomicLong();
            when(repository.saveAndFlush(any())).thenAnswer(invocation -> {
                Project project = invocation.getArgument(0);
                long id = ids.incrementAndGet();
                var field = Project.class.getDeclaredField("id");
                field.setAccessible(true);
                field.set(project, id);
                projects.put(id, project);
                return project;
            });
            when(repository.findById(anyLong())).thenAnswer(invocation -> Optional.ofNullable(projects.get(invocation.getArgument(0))));
            when(repository.findByIdForUpdate(anyLong())).thenAnswer(invocation -> repository.findById(invocation.getArgument(0)));
            return repository;
        }

        @Bean
        PlatformTransactionManager manager() {
            var manager = mock(PlatformTransactionManager.class);
            when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            return manager;
        }
    }

    @BeforeAll
    static void start() {
        context = new SpringApplicationBuilder(HttpConfiguration.class).profiles("project-http-test").web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("http-test", Map.of(
                        "server.address", "127.0.0.1", "server.port", "0",
                        "rendergrid.projects-directory", directory.resolve("projects").toString(),
                        "rendergrid.outputs-directory", directory.resolve("outputs").toString(),
                        "rendergrid.analysis-directory", directory.resolve("analysis").toString(),
                        "rendergrid.upload.max-archive-size", "1KB", "rendergrid.upload.max-expanded-size", "2KB",
                        "rendergrid.upload.max-entries", "10")))).run();
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port"));
    }

    @AfterAll
    static void stop() { if (context != null) context.close(); }

    static byte[] multipart(byte[] file) throws Exception {
        var output = new ByteArrayOutputStream();
        output.write(("--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"sample.zip\"\r\n"
                + "Content-Type: application/zip\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        output.write(file);
        output.write("\r\n--boundary--\r\n".getBytes(StandardCharsets.US_ASCII));
        return output.toByteArray();
    }

    static HttpResponse<String> post(byte[] file) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(base.resolve("/api/v1/projects"))
                    .header("Content-Type", "multipart/form-data; boundary=boundary")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(file))).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void parsesRealMultipartAndDownloadsOriginalArchive() throws Exception {
        byte[] zip = ProjectStorageTest.zip("main.blend");
        var response = post(zip);
        assertEquals(201, response.statusCode(), response.body());
        assertTrue(response.body().contains("main.blend"));
        String location = response.headers().firstValue("Location").orElseThrow();
        String id = location.substring(location.lastIndexOf('/') + 1);
        try (var client = HttpClient.newHttpClient()) {
            var download = client.send(HttpRequest.newBuilder(base.resolve("/api/v1/internal/projects/" + id + "/archive"))
                    .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, download.statusCode());
            assertArrayEquals(zip, download.body());
        }
    }

    @Test
    void returnsJson413ForServletFileAndRequestLimits() throws Exception {
        int before = projects.size();
        for (int size : new int[]{1025, 1024 * 1024 + 2048}) {
            var response = post(new byte[size]);
            assertEquals(413, response.statusCode(), response.body());
            assertTrue(response.body().contains("UPLOAD_LIMIT_EXCEEDED"), response.body());
        }
        assertEquals(before, projects.size());
    }

    @Test
    void doesNotRegisterDisconnectedMultipartUpload() throws Exception {
        int before = projects.size();
        try (Socket socket = new Socket("127.0.0.1", base.getPort())) {
            socket.setSoTimeout(5000);
            var output = socket.getOutputStream();
            output.write(("POST /api/v1/projects HTTP/1.1\r\nHost: localhost\r\n"
                    + "Content-Type: multipart/form-data; boundary=boundary\r\n"
                    + "Content-Length: 900\r\nConnection: close\r\n\r\n"
                    + "--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"broken.zip\"\r\n\r\nPK")
                    .getBytes(StandardCharsets.US_ASCII));
            output.flush();
            socket.shutdownOutput();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.startsWith("HTTP/1.1 400"), response);
        }
        assertEquals(before, projects.size());
    }
}
