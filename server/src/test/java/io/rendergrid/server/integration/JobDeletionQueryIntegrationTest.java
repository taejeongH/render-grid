package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** 삭제 경로에서 실제 실행한 JDBC SQL만 수집해 단건과 일괄 조회 비용을 분리한다. */
@Tag("postgres")
class JobDeletionQueryIntegrationTest {
    private static final String SCHEMA = "rg_delete_query_" + UUID.randomUUID().toString().replace("-", "");
    private static final ThreadLocal<List<String>> SQL = new ThreadLocal<>();
    private static ConfigurableApplicationContext context;

    @Configuration(proxyBeanMethods = false)
    @Profile("deletion-query-test")
    static class QueryConfiguration {
        @Bean static BeanPostProcessor queryRecorder() {
            return new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof DataSource)) return bean;
                    Class<?>[] interfaces = bean instanceof AutoCloseable
                            ? new Class<?>[]{DataSource.class, AutoCloseable.class} : new Class<?>[]{DataSource.class};
                    return Proxy.newProxyInstance(DataSource.class.getClassLoader(), interfaces, (proxy, method, args) -> {
                        Object result = invoke(bean, method, args);
                        return result instanceof Connection connection ? connection(connection) : result;
                    });
                }
            };
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) { throw failure.getCause(); }
    }

    private static Connection connection(Connection connection) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            Object result = invoke(connection, method, args);
            if (!(result instanceof PreparedStatement statement) || !method.getName().equals("prepareStatement")) return result;
            String sql = ((String) args[0]).replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
            return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[]{PreparedStatement.class}, (prepared, execution, values) -> {
                List<String> statements = SQL.get();
                if (statements != null && execution.getName().startsWith("execute")) statements.add(sql);
                return invoke(statement, execution, values);
            });
        });
    }

    @BeforeAll static void start() throws Exception {
        Path directory = Files.createTempDirectory("rendergrid-delete-query-");
        context = new SpringApplicationBuilder(ServerApplication.class, QueryConfiguration.class).profiles("deletion-query-test")
                .web(WebApplicationType.NONE).initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("query-test", Map.ofEntries(
                        Map.entry("rendergrid.worker.api-token", "test-token"),
                        Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")),
                        Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                        Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                        Map.entry("spring.datasource.hikari.schema", SCHEMA), Map.entry("spring.flyway.default-schema", SCHEMA),
                        Map.entry("spring.jpa.properties.hibernate.default_schema", SCHEMA),
                        Map.entry("rendergrid.projects-directory", directory.resolve("projects").toString()),
                        Map.entry("rendergrid.outputs-directory", directory.resolve("outputs").toString()),
                        Map.entry("rendergrid.analysis-directory", directory.resolve("analysis").toString())
                )))).run();
    }

    @AfterAll static void stop() { try { jdbc().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); } finally { context.close(); } }
    @BeforeEach void clear() { jdbc().execute("TRUNCATE job, project, job_deletion_file CASCADE"); }
    private static JdbcTemplate jdbc() { return context.getBean(JdbcTemplate.class); }
    private long project() {
        return jdbc().queryForObject("INSERT INTO project(name, archive_path, created_at) VALUES ('fixture', 'fixture/archive.zip', now()) RETURNING id", Long.class);
    }
    private long job(long projectId) {
        return jdbc().queryForObject("INSERT INTO job(project_id, blend_file_path, scene_name, start_frame, end_frame, status, created_at) VALUES (?, 'scene.blend', 'Scene', 1, 1, 'FAILED', now()) RETURNING id", Long.class, projectId);
    }

    private List<String> capture(String label, Runnable action) {
        List<String> statements = new ArrayList<>();
        SQL.set(statements);
        try { action.run(); }
        finally { SQL.remove(); }
        System.out.println("ISSUE72_SQL " + label + " executions=" + statements.size());
        for (int i = 0; i < statements.size(); i++) System.out.println("ISSUE72_SQL " + label + " " + i + " " + statements.get(i));
        return statements;
    }

    @Test void recordsSingleDeletionWithoutChangingProjectOrCleanupContract() {
        long projectId = project(), jobId = job(projectId);
        List<String> statements = capture("single", () -> {
            try { context.getBean(JobDeletionService.class).delete(jobId); }
            catch (Exception failure) { throw new AssertionError(failure); }
        });
        assertFalse(statements.isEmpty());
        assertTrue(statements.getFirst().contains("project_id"));
        assertFalse(statements.getFirst().contains("scene_name"));
        assertEquals(0, jdbc().queryForObject("SELECT count(*) FROM job", Integer.class));
        assertEquals(1, jdbc().queryForObject("SELECT count(*) FROM project", Integer.class));
    }

    @Test void recordsProjectDeletionWithAllJobLocksBeforeGraphChanges() {
        long projectId = project();
        for (int i = 0; i < 3; i++) job(projectId);
        List<String> statements = capture("project-three", () -> new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
            context.getBean(ProjectRepository.class).findByIdForUpdate(projectId).orElseThrow();
            assertTrue(context.getBean(JobDeletionService.class).prepareProjectDeletion(projectId));
        }));
        int firstDeletion = -1;
        for (int i = 0; i < statements.size(); i++) if (statements.get(i).startsWith("delete from render_output")) { firstDeletion = i; break; }
        assertTrue(firstDeletion > 0);
        assertEquals(3, statements.subList(0, firstDeletion).stream().filter(sql -> sql.contains(".job ") && sql.contains("for no key update")).count());
        assertEquals(3, statements.stream().filter(sql -> sql.contains(".job ") && sql.contains("for no key update")).count());
        assertEquals(1, statements.stream().filter(sql -> sql.contains(".project ") && sql.contains("for no key update")).count());
        assertEquals(0, jdbc().queryForObject("SELECT count(*) FROM job", Integer.class));
        assertEquals(1, jdbc().queryForObject("SELECT count(*) FROM project", Integer.class));
    }

    @Test void managedJobLookupUsesCacheButProjectIdProjectionStillExecutesSql() {
        long projectId = project(), jobId = job(projectId);
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
            context.getBean(ProjectRepository.class).findByIdForUpdate(projectId).orElseThrow();
            JobRepository jobRepository = context.getBean(JobRepository.class);
            Job lockedJob = jobRepository.findByIdForUpdate(jobId).orElseThrow();
            List<String> cached = capture("managed-find", () -> assertSame(lockedJob, jobRepository.findById(jobId).orElseThrow()));
            List<String> projection = capture("managed-projection", () -> assertEquals(projectId, jobRepository.findProjectId(jobId).orElseThrow()));
            assertEquals(0, cached.size());
            assertEquals(1, projection.size());
        });
    }

    @Test void projectDeletionReadsDatabaseStatusEvenWhenManagedEntityIsStale() {
        long projectId = project(), jobId = job(projectId);
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
            context.getBean(ProjectRepository.class).findByIdForUpdate(projectId).orElseThrow();
            Job lockedJob = context.getBean(JobRepository.class).findByIdForUpdate(jobId).orElseThrow();
            jdbc().update("UPDATE job SET status = 'RUNNING' WHERE id = ?", jobId);
            assertEquals("FAILED", lockedJob.getStatus().name());
            assertFalse(context.getBean(JobDeletionService.class).prepareProjectDeletion(projectId));
            assertEquals(1, jdbc().queryForObject("SELECT count(*) FROM job WHERE id = ?", Integer.class, jobId));
        });
    }

    @Test void laterActiveJobPreventsAnyEarlierGraphDeletion() {
        long projectId = project();
        job(projectId); job(projectId);
        long runningJob = job(projectId);
        jdbc().update("UPDATE job SET status = 'RUNNING' WHERE id = ?", runningJob);
        List<String> statements = capture("project-not-ready", () -> new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
            context.getBean(ProjectRepository.class).findByIdForUpdate(projectId).orElseThrow();
            assertFalse(context.getBean(JobDeletionService.class).prepareProjectDeletion(projectId));
        }));
        assertTrue(statements.stream().noneMatch(sql -> sql.startsWith("delete ")));
        assertEquals(3, jdbc().queryForObject("SELECT count(*) FROM job", Integer.class));
        assertEquals(0, jdbc().queryForObject("SELECT count(*) FROM job_deletion_file", Integer.class));
    }

    @Test void singleDeletionPreservesStoredMetadataAndOtherProjectJobs() throws Exception {
        long projectId = project(), deletedJob = job(projectId), retainedJob = job(project());
        String result = "{\"scenes\":[{\"name\":\"Scene\",\"startFrame\":1,\"endFrame\":1}],\"diagnostics\":[]}";
        jdbc().update("INSERT INTO metadata_analysis(project_id, blend_file, status, requested_at, result_json, result_version) VALUES (?, 'scene.blend', 'READY', now(), ?, 'fixture')", projectId, result);
        context.getBean(JobDeletionService.class).delete(deletedJob);
        assertEquals(result, jdbc().queryForObject("SELECT result_json FROM metadata_analysis WHERE project_id = ?", String.class, projectId));
        assertEquals(1, jdbc().queryForObject("SELECT count(*) FROM job WHERE id = ?", Integer.class, retainedJob));
        assertEquals(2, jdbc().queryForObject("SELECT count(*) FROM project", Integer.class));
    }
}
