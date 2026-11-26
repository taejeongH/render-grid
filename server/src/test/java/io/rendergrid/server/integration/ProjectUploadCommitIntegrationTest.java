package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.domain.job.dto.CreateJobRequest;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.domain.project.service.ProjectService;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;

/** 새 전용 DB에서 실제 Repository proxy/JpaTransactionManager를 유지하고 callback만 실패시킨다. */
@Tag("postgres")
class ProjectUploadCommitIntegrationTest {
    private static final String SCHEMA = "rg_upload136_" + UUID.randomUUID().toString().replace("-", "");
    private static final AtomicReference<RuntimeException> AFTER_COMMIT_FAILURE = new AtomicReference<>();
    private static final AtomicBoolean ORIGINAL_REPOSITORY_PROXY = new AtomicBoolean();
    private static ConfigurableApplicationContext context;
    private static Path directory;

    @Configuration(proxyBeanMethods = false)
    @Profile("project-upload-136")
    static class CallbackConfiguration {
        @Bean static BeanPostProcessor repositoryCallback() {
            return new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof ProjectRepository)) return bean;
                    ORIGINAL_REPOSITORY_PROXY.set(AopUtils.isAopProxy(bean));
                    var factory = new ProxyFactory(bean);
                    factory.addAdvice((MethodInterceptor) invocation -> {
                        Object result = invocation.proceed();
                        if (invocation.getMethod().getName().equals("saveAndFlush")) {
                            RuntimeException failure = AFTER_COMMIT_FAILURE.getAndSet(null);
                            if (failure != null) {
                                assertTrue(TransactionSynchronizationManager.isSynchronizationActive());
                                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                                    @Override public void afterCommit() { throw failure; }
                                });
                            }
                        }
                        return result;
                    });
                    return factory.getProxy();
                }
            };
        }
    }

    @BeforeAll static void start() throws Exception {
        String url = System.getenv("TEST_DB_URL");
        assertNotNull(url, "새 전용 PostgreSQL 주소가 필요합니다.");
        assertTrue(url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/rendergrid_issue136_[a-f0-9]{32}"), "기존 DB를 사용할 수 없습니다.");
        directory = Files.createTempDirectory("rendergrid-upload136-");
        context = new SpringApplicationBuilder(ServerApplication.class, CallbackConfiguration.class)
                .profiles("project-upload-136").web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("upload136", Map.ofEntries(
                        Map.entry("rendergrid.worker.api-token", "new-test-token"),
                        Map.entry("spring.datasource.url", url),
                        Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                        Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                        Map.entry("spring.datasource.hikari.schema", SCHEMA),
                        Map.entry("spring.flyway.default-schema", SCHEMA),
                        Map.entry("spring.jpa.properties.hibernate.default_schema", SCHEMA),
                        Map.entry("rendergrid.projects-directory", directory.resolve("projects").toString()),
                        Map.entry("rendergrid.outputs-directory", directory.resolve("outputs").toString()),
                        Map.entry("rendergrid.analysis-directory", directory.resolve("analysis").toString())
                )))).run();
        assertInstanceOf(JpaTransactionManager.class, context.getBean(PlatformTransactionManager.class));
        assertTrue(ORIGINAL_REPOSITORY_PROXY.get());
        assertFalse(AopUtils.isAopProxy(service()));
    }

    @BeforeEach void clear() throws Exception {
        AFTER_COMMIT_FAILURE.set(null);
        jdbc().execute("TRUNCATE project CASCADE");
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).filter(path -> !path.equals(directory)).toList()) Files.delete(path);
        }
    }

    @AfterAll static void stop() throws Exception {
        if (context != null) {
            try { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }
            finally { context.close(); }
        }
        if (directory != null) {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static ProjectService service() { return context.getBean(ProjectService.class); }
    private static JdbcTemplate jdbc() { return context.getBean(JdbcTemplate.class); }
    private static byte[] archive() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("main.blend"));
            zip.write("저장과 참조만 검증하는 fixture".getBytes());
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }
    private static MockMultipartFile upload(byte[] bytes) { return new MockMultipartFile("file", "fixture.zip", "application/zip", bytes); }
    private static long count() { return jdbc().queryForObject("SELECT count(*) FROM project", Long.class); }
    private static Path storedArchive(long id) { return directory.resolve("projects").resolve(jdbc().queryForObject("SELECT archive_path FROM project WHERE id = ?", String.class, id)); }

    @Test void realJpaCommitPersistsRowAndArchiveDespiteAfterCommitException() throws Exception {
        byte[] bytes = archive();
        var failure = new IllegalStateException("검증용 afterCommit callback 예외");
        AFTER_COMMIT_FAILURE.set(failure);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> service().uploadProject(upload(bytes))));
        assertEquals(1, count());
        long id = jdbc().queryForObject("SELECT id FROM project", Long.class);
        assertArrayEquals(bytes, Files.readAllBytes(storedArchive(id)));
        assertEquals(List.of("main.blend"), service().getProjectDetail(id).blendFiles());
    }

    @Test void realConstraintFailureRollsBackAndCleansRequestFiles() throws Exception {
        jdbc().execute("ALTER TABLE project ADD CONSTRAINT reject_fixture CHECK (name <> 'fixture.zip')");
        try {
            assertThrows(DataIntegrityViolationException.class, () -> service().uploadProject(upload(archive())));
            assertEquals(0, count());
            try (var files = Files.list(directory.resolve("projects"))) { assertEquals(0, files.count()); }
        } finally { jdbc().execute("ALTER TABLE project DROP CONSTRAINT reject_fixture"); }
    }

    @Test void successfulUploadAllowsMetadataAndJobAccessWithoutReanalyzing() throws Exception {
        var project = service().uploadProject(upload(archive()));
        var metadata = context.getBean(MetadataAnalysisService.class);
        assertEquals("PENDING", metadata.request(project.id(), "main.blend", false).status());
        jdbc().update("UPDATE metadata_analysis SET status='READY', result_json=? WHERE project_id=?", """
                {"scenes":[{"name":"Scene","startFrame":1,"endFrame":2}],"diagnostics":[],"blenderVersion":"fixture","analyzerVersion":"fixture"}
                """, project.id());
        assertEquals("Scene", metadata.getScenes(project.id(), "main.blend").scenes().getFirst().name());
        var job = context.getBean(JobService.class).createJob(new CreateJobRequest(project.id(), "main.blend", "Scene", 1, 2));
        assertEquals(2, job.totalTasks());
        assertTrue(Files.isRegularFile(storedArchive(project.id())));
    }

    @Test void concurrentResubmissionsCreateSeparateRowsAndFiles() throws Exception {
        byte[] bytes = archive();
        var go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { go.await(); return service().uploadProject(upload(bytes)); });
            var second = executor.submit(() -> { go.await(); return service().uploadProject(upload(bytes)); });
            go.countDown();
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertNotEquals(a.id(), b.id());
            assertEquals(2, count());
            assertArrayEquals(bytes, Files.readAllBytes(storedArchive(a.id())));
            assertArrayEquals(bytes, Files.readAllBytes(storedArchive(b.id())));
        }
    }

    @Test void concurrentDeletionRequestsKeepOriginalUntilExistingCleanupRuns() throws Exception {
        var project = service().uploadProject(upload(archive()));
        Path archive = storedArchive(project.id());
        var deletion = context.getBean(ProjectDeletionService.class);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> deletion.request(project.id()));
            var second = executor.submit(() -> deletion.request(project.id()));
            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertTrue(second.get(10, TimeUnit.SECONDS));
        }
        assertTrue(Files.exists(archive));
        deletion.progress(project.id());
        assertEquals(0, count());
        assertFalse(Files.exists(archive));
    }
}
