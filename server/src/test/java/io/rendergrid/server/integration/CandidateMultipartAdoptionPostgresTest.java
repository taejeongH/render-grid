package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.output.service.ResultTransferFinalizeService;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;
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
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 사전 준비한 전용 PostgreSQL만 사용한다. 이 클래스는 환경을 설치하거나 정리하지 않는다.
 * S3 완료 근거는 DB fixture다. 실제 S3 검증이나 Worker 프로세스 종료 증거가 아니다.
 */
@Tag("postgres")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CandidateMultipartAdoptionPostgresTest {
    private static final String PROFILE = "rg159-pg-adoption-test";
    private static final String TARGET = "e".repeat(64);
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ThreadLocal<Consumer<String>> LOCK_OBSERVER = new ThreadLocal<>();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private ConfigurableApplicationContext context;
    private Settings settings;
    private JdbcTemplate jdbcTemplate;
    private EntityManagerFactory entityManagerFactory;
    private ResultTransferFinalizeService finalizer;
    private TaskCancellationService cancellationService;

    @RegisterExtension
    final TestWatcher stopAfterFailure = new TestWatcher() {
        @Override public void testFailed(ExtensionContext ignored, Throwable failure) { stopped.set(true); }
        @Override public void testAborted(ExtensionContext ignored, Throwable failure) { stopped.set(true); }
    };

    /** 연결 전 승인값과 주소를 확인한다. 명칭만으로 전용성이나 운영 환경 부재를 증명하지 않는다. */
    private record Settings(String run, String database, String schema, String user, String password,
                            String url, Path root) {
        static Settings approved() throws Exception {
            require(System.getenv().keySet().stream().noneMatch(key -> key.startsWith("SPRING_"))
                    && System.getProperties().stringPropertyNames().stream().noneMatch(key -> key.startsWith("spring.")),
                    "상속된 Spring 프로필·설정 주입을 허용하지 않습니다.");
            String run = required("RG159_PG_RUN_ID");
            require(run.matches("[a-f0-9]{32}"), "전용 실행 식별자가 필요합니다.");
            require(run.equals(required("RG159_PG_EXECUTION_APPROVAL")), "별도 단발 DB 실행 승인이 필요합니다.");
            require(PROFILE.equals(required("RG159_PG_PROFILE")), "전용 테스트 프로필이 필요합니다.");
            String database = required("RG159_PG_DATABASE"), schema = required("RG159_PG_SCHEMA");
            String user = required("RG159_PG_USER"), port = required("RG159_PG_PORT");
            require(database.equals("rg159_test_" + run) && schema.equals("rg159_test_" + run)
                    && user.equals("rg159_test_" + run), "승인한 전용 DB·schema·사용자만 허용합니다.");
            require(port.matches("[1-9][0-9]{0,4}") && Integer.parseInt(port) <= 65535,
                    "전용 loopback PostgreSQL 포트가 필요합니다.");
            Path root = Path.of(required("RG159_PG_ROOT"));
            require(root.isAbsolute() && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(root) && root.equals(root.toRealPath()), "기존 전용 출력 루트가 필요합니다.");
            Path module = Path.of(System.getProperty("user.dir")).toRealPath();
            require(module.getFileName().toString().equals("server")
                    && Files.isRegularFile(module.getParent().resolve("settings.gradle.kts"))
                    && root.equals(module.resolve("build/verification/rg159-pg-" + run)),
                    "현재 server 모듈 build/verification의 승인된 실행 루트만 허용합니다.");
            try (var entries = Files.list(root)) { require(entries.findAny().isEmpty(), "출력 루트는 비어 있어야 합니다."); }
            String url = "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
            require(url.equals(required("TEST_DB_URL")) && user.equals(required("TEST_DB_USERNAME")),
                    "Gradle TEST_DB 주소·사용자는 RG159 전용 설정과 정확히 같아야 합니다.");
            String password = required("RG159_PG_PASSWORD");
            require(password.equals(required("TEST_DB_PASSWORD")), "Gradle TEST_DB 자격과 전용 자격이 다릅니다.");
            return new Settings(run, database, schema, user, password, url, root);
        }
        Properties properties() {
            Properties properties = new Properties();
            properties.setProperty("user", user); properties.setProperty("password", password);
            properties.setProperty("currentSchema", schema); properties.setProperty("connectTimeout", "3");
            properties.setProperty("socketTimeout", "10"); properties.setProperty("ApplicationName", PROFILE);
            return properties;
        }
        Connection open() throws SQLException { return DriverManager.getConnection(url, properties()); }
        String table(String name) { return schema + "." + name; }
        @Override public String toString() { return "Settings[전용 식별자와 비밀값 생략]"; }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        require(value != null && !value.isBlank(), "필수 전용 실행 설정이 없습니다: " + key);
        return value;
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    /** Repository 호출은 실제 proxy로 통과시킨다. 결과·잠금·트랜잭션을 대체하지 않는다. */
    @Configuration(proxyBeanMethods = false)
    @Profile(PROFILE)
    static class FixtureConfiguration {
        @Bean S3PutGateway fixturePutGateway() {
            return mock(S3PutGateway.class, invocation -> {
                if (invocation.getMethod().getName().equals("targetFingerprint")) return TARGET;
                // 실제 SDK 자원을 만들지 않은 mock의 생명주기 종료만 무동작으로 허용한다.
                if (invocation.getMethod().getName().equals("close")) return null;
                if (invocation.getMethod().getDeclaringClass() == Object.class)
                    return switch (invocation.getMethod().getName()) {
                        case "toString" -> "네트워크 금지 S3 fixture";
                        case "hashCode" -> System.identityHashCode(invocation.getMock());
                        case "equals" -> invocation.getMock() == invocation.getArgument(0);
                        default -> throw new AssertionError("예상하지 못한 Object 호출입니다.");
                    };
                throw new AssertionError("외부 S3 gateway 호출은 허용되지 않습니다.");
            });
        }
        @Bean static BeanPostProcessor lockObserver() {
            return new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    String kind = bean instanceof ProjectRepository ? "project" : bean instanceof JobRepository ? "job" : null;
                    if (kind == null) return bean;
                    ProxyFactory proxy = new ProxyFactory(bean);
                    proxy.addAdvice((MethodInterceptor) call -> {
                        Consumer<String> observer = LOCK_OBSERVER.get();
                        boolean watched = observer != null && call.getMethod().getName().equals("findByIdForUpdate");
                        if (watched) observer.accept(kind + ":before");
                        Object result = call.proceed();
                        if (watched) observer.accept(kind + ":acquired");
                        return result;
                    });
                    return proxy.getProxy();
                }
            };
        }
    }

    @BeforeAll void startOnlyApprovedDatabase() throws Exception {
        settings = Settings.approved();
        // 이 SELECT는 사전 schema 소유자·전용성 표식을 확인한다. 자동 생성하지 않는다.
        try (Connection connection = settings.open(); var statement = connection.prepareStatement("""
                SELECT current_database(), current_user, current_schema(),
                       pg_get_userbyid(n.nspowner), obj_description(n.oid, 'pg_namespace'),
                       r.rolsuper, r.rolcreatedb, r.rolcreaterole, r.rolreplication, r.rolbypassrls,
                       host(inet_server_addr())
                FROM pg_namespace n JOIN pg_roles r ON r.rolname = current_user
                WHERE n.nspname = ?
                """)) {
            connection.setReadOnly(true); statement.setQueryTimeout(5); statement.setString(1, settings.schema());
            try (var row = statement.executeQuery()) {
                require(row.next() && settings.database().equals(row.getString(1)) && settings.user().equals(row.getString(2))
                        && settings.schema().equals(row.getString(3)) && settings.user().equals(row.getString(4)),
                        "사전 준비한 전용 DB/schema 소유권과 일치하지 않습니다.");
                require(("rg159:dedicated:" + settings.run() + ":" + settings.database() + ":" + settings.user()).equals(row.getString(5)),
                        "사용자가 사전 기록한 전용 schema 표식이 필요합니다.");
                require(!row.getBoolean(6) && !row.getBoolean(7) && !row.getBoolean(8) && !row.getBoolean(9)
                        && !row.getBoolean(10) && "127.0.0.1".equals(row.getString(11)), "관리자·원격 DB 연결을 허용하지 않습니다.");
            }
            // Spring/Hikari/파일 초기화 전에 승인된 연결에서 SELECT만으로 검사한다.
            JdbcTemplate probe = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            probe.setQueryTimeout(5);
            verifyPreparedSchema(probe);
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("spring.profiles.active", PROFILE);
        properties.put("spring.config.location", "classpath:/application.yml");
        properties.put("spring.config.additional-location", "");
        properties.put("spring.config.import", "");
        properties.put("spring.datasource.url", settings.url());
        properties.put("spring.datasource.username", settings.user());
        properties.put("spring.datasource.password", settings.password());
        properties.put("spring.datasource.hikari.schema", settings.schema());
        properties.put("spring.datasource.hikari.maximum-pool-size", "4");
        properties.put("spring.datasource.hikari.minimum-idle", "0");
        properties.put("spring.datasource.hikari.connection-timeout", "3000");
        properties.put("spring.datasource.hikari.transaction-isolation", "TRANSACTION_READ_COMMITTED");
        properties.put("spring.datasource.hikari.data-source-properties.connectTimeout", "3");
        properties.put("spring.datasource.hikari.data-source-properties.socketTimeout", "10");
        properties.put("spring.datasource.hikari.data-source-properties.ApplicationName", PROFILE);
        properties.put("spring.jpa.properties.hibernate.default_schema", settings.schema());
        properties.put("spring.jpa.hibernate.ddl-auto", "validate");
        properties.put("spring.flyway.enabled", "false");
        properties.put("spring.sql.init.mode", "never");
        properties.put("rendergrid.worker.api-token", "fixture-not-a-worker-token");
        properties.put("rendergrid.worker.detection-enabled", "false");
        properties.put("rendergrid.projects.deletion-enabled", "false");
        properties.put("rendergrid.metadata.queue.enabled", "false");
        properties.put("rendergrid.scheduler.assignment-mode", "PULL");
        properties.put("rendergrid.projects-directory", settings.root().resolve("projects").toString());
        properties.put("rendergrid.outputs-directory", settings.root().resolve("outputs").toString());
        properties.put("rendergrid.analysis-directory", settings.root().resolve("analysis").toString());
        properties.put("rendergrid.s3-put.test-enabled", "true");
        properties.put("rendergrid.s3-put.endpoint", "http://127.0.0.1:9");
        properties.put("rendergrid.s3-put.region", "fixture"); properties.put("rendergrid.s3-put.bucket", "fixture-bucket");
        properties.put("rendergrid.s3-put.access-key", "unused"); properties.put("rendergrid.s3-put.secret-key", "unused");
        properties.put("rendergrid.s3-put.url-ttl", "30s"); properties.put("rendergrid.s3-put.max-file-size", "1024");
        // JVM/영구 환경은 바꾸지 않는다. 외부 파일·상속 프로필보다 먼저 전용 설정을 제공한다.
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("approved-rg159-only", properties));
        environment.setActiveProfiles(PROFILE);
        context = new SpringApplicationBuilder(ServerApplication.class, FixtureConfiguration.class).environment(environment)
                .web(WebApplicationType.NONE).initializers(app -> {
                    require(List.of(app.getEnvironment().getActiveProfiles()).equals(List.of(PROFILE)), "초기화 전 프로필이 다릅니다.");
                    properties.forEach((key, value) -> require(value.toString().equals(app.getEnvironment().getProperty(key)),
                            "초기화 전 허용 설정이 변경됐습니다: " + key));
                }).run();
        require(List.of(context.getEnvironment().getActiveProfiles()).equals(List.of(PROFILE)), "추가 실행 프로필은 금지합니다.");
        jdbcTemplate = new JdbcTemplate(context.getBean(DataSource.class)); jdbcTemplate.setQueryTimeout(10);
        entityManagerFactory = context.getBean(EntityManagerFactory.class);
        finalizer = context.getBean(ResultTransferFinalizeService.class);
        cancellationService = context.getBean(TaskCancellationService.class);
        require(AopUtils.isAopProxy(finalizer) && AopUtils.isAopProxy(cancellationService), "실제 Spring 트랜잭션 proxy가 필요합니다.");
        require(context.getBeansOfType(S3PutGateway.class).size() == 1, "S3 fixture 하나만 허용합니다.");
    }

    private void verifyPreparedSchema(JdbcTemplate probe) {
        Integer version = probe.queryForObject("SELECT max(version::integer) FROM "
                + settings.table("flyway_schema_history") + " WHERE success AND version IS NOT NULL", Integer.class);
        require(Integer.valueOf(21).equals(version), "사전에 V21까지 구성한 schema만 허용합니다.");
        requireConstraint(probe, "render_output", "uq_output_task", false, "UNIQUE (task_id)");
        requireConstraint(probe, "render_output", "fk_output_transfer_owner", true, "FOREIGN KEY", "result_transfer");
        requireConstraint(probe, "render_output", "ck_output_locator", false, "TRUSTED_WORKER_MULTIPART", "COMPOSITE");
        requireConstraint(probe, "result_transfer", "ck_transfer_multipart_plan", false, "COMPLETED", "COMPOSITE");
        requireConstraint(probe, "result_transfer", "fk_transfer_attempt", false, "FOREIGN KEY", "task_attempt");
        for (String table : List.of("project", "job", "task", "worker", "task_attempt", "render_output", "result_transfer")) {
            require(Long.valueOf(0).equals(probe.queryForObject("SELECT count(*) FROM " + settings.table(table), Long.class)),
                    "기존 업무 행이 있는 schema를 재사용하지 않습니다: " + table);
        }
    }

    private void requireConstraint(JdbcTemplate probe, String table, String name, boolean deferred, String... tokens) {
        var rows = probe.queryForList("""
                SELECT c.condeferrable, c.condeferred, pg_get_constraintdef(c.oid) AS definition
                FROM pg_constraint c JOIN pg_class t ON t.oid=c.conrelid
                JOIN pg_namespace n ON n.oid=t.relnamespace
                WHERE n.nspname=? AND t.relname=? AND c.conname=?
                """, settings.schema(), table, name);
        require(rows.size() == 1, "V21 제약이 없거나 중복됩니다: " + name);
        var row = rows.getFirst();
        require(Boolean.valueOf(deferred).equals(row.get("condeferrable"))
                && Boolean.valueOf(deferred).equals(row.get("condeferred")), "제약 지연 설정이 다릅니다: " + name);
        String definition = (String) row.get("definition");
        for (String token : tokens) require(definition.contains(token), "제약 내용이 다릅니다: " + name);
    }

    @BeforeEach void noContinuationAfterUnknown() { require(!stopped.get(), "이전 실패 뒤 추가 DB 시나리오는 금지합니다."); }
    @AfterAll void closeConnectionsWithoutDeletingEvidence() {
        if (context != null) context.close();
        // schema·행·trigger·파일은 보존한다. 자동 DROP/DELETE/TRUNCATE/프로세스 종료는 없다.
    }

    private TransactionTemplate transaction() {
        TransactionTemplate transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(20);
        return transaction;
    }
    private EntityManager entityManager() {
        return Objects.requireNonNull(EntityManagerFactoryUtils.getTransactionalEntityManager(entityManagerFactory));
    }
    private void bounds() {
        require(TransactionSynchronizationManager.isActualTransactionActive(), "물리 트랜잭션이 필요합니다.");
        jdbcTemplate.execute("SET LOCAL lock_timeout = '5s'");
        jdbcTemplate.execute("SET LOCAL statement_timeout = '10s'");
        jdbcTemplate.execute("SET LOCAL idle_in_transaction_session_timeout = '20s'");
        assertEquals("read committed", jdbcTemplate.queryForObject("SHOW transaction_isolation", String.class));
    }
    private record Candidate(long attempt, UUID transfer, String secret) {}
    private record Fixture(long project, long job, long task, long replacement, Candidate first, Candidate second) {}
    private Fixture seed(boolean twoCandidates) {
        return transaction().execute(status -> {
            bounds(); EntityManager manager = entityManager();
            Project project = new Project("rg159-" + settings.run(), "fixture/no-archive.zip", NOW); manager.persist(project);
            Job job = new Job(project.getId(), "fixture.blend", "Scene", 1, 1, JobStatus.RUNNING, NOW, NOW, null); manager.persist(job);
            Task task = new Task(job.getId(), 1, TaskStatus.RUNNING, 1, 0, null, NOW, NOW); manager.persist(task); manager.flush();
            long worker = jdbcTemplate.queryForObject("INSERT INTO " + settings.table("worker")
                    + " (name,status,created_at) VALUES (?, 'IDLE', ?) RETURNING id", Long.class,
                    "rg159-" + UUID.randomUUID(), Timestamp.from(NOW));
            String fingerprint = RecoveryCredential.fingerprint(job, task);
            Candidate first = candidate(manager, task.getId(), worker, 1, fingerprint, "key-" + UUID.randomUUID(), "v1");
            Candidate second = twoCandidates ? candidate(manager, task.getId(), worker, 2, fingerprint, "key-" + UUID.randomUUID(), "v2") : null;
            TaskAttempt replacement = new TaskAttempt(task.getId(), worker, 1, twoCandidates ? 3 : 2, AttemptStatus.RUNNING,
                    NOW.plusSeconds(60), NOW.minusSeconds(30), NOW.minusSeconds(20), null, null, null);
            manager.persist(replacement); manager.flush(); task.referenceAttempt(replacement); manager.flush();
            return new Fixture(project.getId(), job.getId(), task.getId(), replacement.getId(), first, second);
        });
    }
    private Candidate candidate(EntityManager manager, long task, long worker, int number, String fingerprint, String key, String version) {
        String secret = RecoveryCredential.issue();
        TaskAttempt attempt = new TaskAttempt(task, worker, 1, number, AttemptStatus.EXPIRED,
                NOW.minusSeconds(1), NOW.minusSeconds(30), NOW.minusSeconds(20), NOW.minusSeconds(1), null, null);
        attempt.initializeRecovery(RecoveryCredential.hash(secret), fingerprint); attempt.recordPhysicalStop(NOW);
        manager.persist(attempt); manager.flush();
        UUID id = UUID.randomUUID(); manager.persist(transfer(id, task, attempt.getId(), fingerprint, key, version)); manager.flush();
        return new Candidate(attempt.getId(), id, secret);
    }
    private ResultTransfer transfer(UUID id, long task, long attempt, String fingerprint, String key, String version) {
        String whole = "a".repeat(64), partSha = "c".repeat(64);
        ResultTransfer transfer = new ResultTransfer(id, task, attempt, 1, fingerprint, ResultTransfer.Purpose.CANDIDATE,
                "fixture-bucket", key, 3, "PNG", whole, NOW);
        var plan = new MultipartTransferRequest(new ResultTransferPutRequest(ResultTransfer.Purpose.CANDIDATE, fingerprint, 1, "PNG", 3, whole),
                List.of(new MultipartTransferRequest.Part(1, 3, partSha)));
        var manifest = new MultipartCompletionRequest(List.of(new MultipartCompletionRequest.Part(1, 3, partSha, "one")));
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("partNumber", 1); part.put("size", 3); part.put("etag", "one"); part.put("checksumSHA256", null);
        String upload = "fixture-" + id;
        Map<String, Object> receipt = Map.of("operation", "COMPLETE", "uploadId", upload, "versionId", version,
                "checksumType", "COMPOSITE", "checksum", MultipartEvidence.composite(plan), "listParts", List.of(part));
        transfer.reserveMultipart(JSON.writeValueAsString(plan), TARGET, NOW.plusSeconds(60), NOW);
        transfer.multipartCreated(upload, NOW);
        transfer.reserveMultipartOperation(ResultTransfer.MultipartOperation.COMPLETING, JSON.writeValueAsString(manifest), NOW);
        transfer.completeMultipartEvidence(version, MultipartEvidence.composite(plan), JSON.writeValueAsString(receipt), NOW);
        return transfer;
    }
    private String adopt(Candidate candidate) {
        return finalizer.finalizeCandidate(candidate.attempt(), candidate.transfer(), candidate.secret()).status();
    }
    private String committed(Supplier<String> action) {
        return transaction().execute(status -> { bounds(); String result = action.get(); entityManager().flush(); return result; });
    }
    private Map<String, List<String>> snapshot(Fixture fixture) throws SQLException {
        Map<String, List<String>> result = new LinkedHashMap<>();
        // 영속성 컨텍스트와 분리된 연결에서 커밋 결과만 읽는다. 원문은 로그에 출력하지 않는다.
        try (Connection connection = settings.open()) {
            connection.setReadOnly(true);
            for (String table : List.of("project", "job", "task", "task_attempt", "render_output", "result_transfer")) {
                String predicate = switch (table) { case "project", "job", "task" -> "id = ?"; default -> "task_id = ?"; };
                long id = table.equals("project") ? fixture.project() : table.equals("job") ? fixture.job() : fixture.task();
                String sql = "SELECT to_jsonb(r)::text FROM " + settings.table(table) + " r WHERE " + predicate + " ORDER BY id";
                try (var statement = connection.prepareStatement(sql)) {
                    statement.setQueryTimeout(5); statement.setLong(1, id); List<String> rows = new ArrayList<>();
                    try (var query = statement.executeQuery()) { while (query.next()) rows.add(query.getString(1)); }
                    result.put(table, List.copyOf(rows));
                }
            }
        }
        return result;
    }
    private static void unchanged(Map<String, List<String>> before, Map<String, List<String>> after) {
        for (String table : before.keySet()) assertTrue(before.get(table).equals(after.get(table)), "행 snapshot 불일치: " + table);
    }
    private static Map<?, ?> row(String json) { return JSON.readValue(json, Map.class); }
    private static void unchangedExcept(String before, String after, List<String> allowed) {
        Map<?, ?> old = row(before), current = row(after);
        assertTrue(old.keySet().equals(current.keySet()), "snapshot 컬럼 집합이 다릅니다.");
        for (Object key : old.keySet()) if (!allowed.contains(key))
            assertTrue(Objects.equals(old.get(key), current.get(key)), "허용되지 않은 컬럼 변화: " + key);
    }
    private static Map<?, ?> attemptRow(Map<String, List<String>> state, long id) {
        return state.get("task_attempt").stream().map(CandidateMultipartAdoptionPostgresTest::row)
                .filter(value -> ((Number) value.get("id")).longValue() == id).findFirst().orElseThrow();
    }
    private static void adoptionChangesOnly(Fixture fixture, Map<String, List<String>> before, Map<String, List<String>> after) {
        assertTrue(before.get("project").equals(after.get("project")), "Project는 채택으로 변경되지 않습니다.");
        assertTrue(before.get("result_transfer").equals(after.get("result_transfer")), "전송·receipt·버전은 불변이어야 합니다.");
        assertTrue(before.get("render_output").isEmpty()); assertEquals(1, after.get("render_output").size());
        Map<?, ?> output = row(after.get("render_output").getFirst());
        Map<?, ?> evidence = before.get("result_transfer").stream().map(CandidateMultipartAdoptionPostgresTest::row)
                .filter(value -> fixture.first().transfer().toString().equals(value.get("id"))).findFirst().orElseThrow();
        Object adoptedAt = output.get("adopted_at"); assertNotNull(adoptedAt);
        assertEquals(fixture.first().transfer().toString(), output.get("result_transfer_id"));
        assertEquals(fixture.first().attempt(), ((Number) output.get("attempt_id")).longValue());
        assertEquals("S3", output.get("storage_backend")); assertEquals("TRUSTED_WORKER_MULTIPART", output.get("verification_proof"));
        assertEquals("COMPOSITE", output.get("storage_checksum_type")); assertEquals("a".repeat(64), output.get("sha256"));
        assertEquals(evidence.get("bucket"), output.get("storage_bucket"));
        assertEquals(evidence.get("object_key"), output.get("storage_object_key"));
        assertEquals(evidence.get("version_id"), output.get("storage_version_id"));
        assertEquals(evidence.get("storage_checksum_value"), output.get("storage_checksum_value"));
        assertEquals(evidence.get("expected_size"), output.get("file_size"));
        assertEquals(evidence.get("file_format"), output.get("file_format"));
        unchangedExcept(before.get("task").getFirst(), after.get("task").getFirst(), List.of("status", "updated_at", "retry_available_at"));
        assertEquals("COMPLETED", row(after.get("task").getFirst()).get("status"));
        assertEquals(adoptedAt, row(after.get("task").getFirst()).get("updated_at"));
        assertNull(row(after.get("task").getFirst()).get("retry_available_at"));
        unchangedExcept(before.get("job").getFirst(), after.get("job").getFirst(), List.of("status", "finished_at"));
        assertEquals("COMPLETED", row(after.get("job").getFirst()).get("status"));
        assertNotNull(row(after.get("job").getFirst()).get("finished_at"));
        assertEquals(before.get("task_attempt").size(), after.get("task_attempt").size());
        for (String oldJson : before.get("task_attempt")) {
            Map<?, ?> old = row(oldJson); long id = ((Number) old.get("id")).longValue();
            Map<?, ?> current = attemptRow(after, id);
            if (id == fixture.first().attempt()) { assertTrue(old.equals(current), "승자 source는 그대로 보존합니다."); continue; }
            String newJson = after.get("task_attempt").stream().filter(value -> ((Number) row(value).get("id")).longValue() == id).findFirst().orElseThrow();
            unchangedExcept(oldJson, newJson, List.of("status", "finished_at", "stop_requested_at", "stop_confirmed_at", "stop_reason"));
            assertEquals("EXPIRED", current.get("status")); assertEquals("RESULT_SUPERSEDED", current.get("stop_reason"));
            assertEquals(adoptedAt, current.get("stop_requested_at"));
            assertEquals(old.get("execution_stopped_at") == null ? null : adoptedAt, current.get("stop_confirmed_at"));
            assertEquals("RUNNING".equals(old.get("status")) ? adoptedAt : old.get("finished_at"), current.get("finished_at"));
        }
    }

    @Test void db1FirstCommitExactReplayAndIdentityConflict() throws Exception {
        Fixture fixture = seed(false);
        assertEquals("ACCEPTED", committed(() -> adopt(fixture.first())));
        var after = snapshot(fixture); assertEquals(1, after.get("render_output").size());
        var output = JSON.readTree(after.get("render_output").getFirst());
        assertEquals(fixture.first().transfer().toString(), output.path("result_transfer_id").asString());
        assertEquals("TRUSTED_WORKER_MULTIPART", output.path("verification_proof").asString());
        assertEquals("COMPOSITE", output.path("storage_checksum_type").asString());
        assertEquals("a".repeat(64), output.path("sha256").asString());
        assertNotEquals(MultipartEvidence.base64("a".repeat(64)), output.path("storage_checksum_value").asString());
        assertEquals("COMPLETED", JSON.readTree(after.get("task").getFirst()).path("status").asString());
        assertEquals("COMPLETED", JSON.readTree(after.get("job").getFirst()).path("status").asString());
        var replacement = jdbcTemplate.queryForMap("SELECT stop_requested_at,stop_confirmed_at FROM "
                + settings.table("task_attempt") + " WHERE id=?", fixture.replacement());
        assertNotNull(replacement.get("stop_requested_at")); assertNull(replacement.get("stop_confirmed_at"));
        assertEquals("ACCEPTED", committed(() -> adopt(fixture.first()))); unchanged(after, snapshot(fixture));
        Candidate conflicting = transaction().execute(status -> {
            bounds(); Task task = entityManager().find(Task.class, fixture.task()); Job job = entityManager().find(Job.class, fixture.job());
            UUID id = UUID.randomUUID(); entityManager().persist(transfer(id, fixture.task(), fixture.first().attempt(),
                    RecoveryCredential.fingerprint(job, task), "conflict-" + UUID.randomUUID(), "other-version")); entityManager().flush();
            return new Candidate(fixture.first().attempt(), id, fixture.first().secret());
        });
        var beforeConflict = snapshot(fixture);
        BusinessException failure = assertThrows(BusinessException.class, () -> committed(() -> adopt(conflicting)));
        assertEquals(OutputErrorCode.OUTPUT_CONFLICT, failure.getErrorCode()); unchanged(beforeConflict, snapshot(fixture));
        // 같은 bucket/key의 두 transfer는 uq_transfer_object가 금지하므로 위 사례는 복합 충돌이다.
        // key와 version은 각각 새 소유 fixture에서 한 가지 identity 차이만 만든다.
        for (String difference : List.of("key", "version")) {
            Fixture isolated = seed(false); assertEquals("ACCEPTED", committed(() -> adopt(isolated.first())));
            transaction().executeWithoutResult(status -> {
                bounds();
                if (difference.equals("key")) jdbcTemplate.update("UPDATE " + settings.table("result_transfer")
                        + " SET object_key=? WHERE id=?", "changed-" + UUID.randomUUID(), isolated.first().transfer());
                else jdbcTemplate.update("UPDATE " + settings.table("result_transfer")
                        + " SET version_id=?,multipart_receipt=jsonb_set(multipart_receipt::jsonb,'{versionId}',to_jsonb(CAST(? AS text)),false)::text WHERE id=?",
                        "other-version", "other-version", isolated.first().transfer());
            });
            var changedEvidence = snapshot(isolated);
            BusinessException conflict = assertThrows(BusinessException.class, () -> committed(() -> adopt(isolated.first())));
            assertEquals(OutputErrorCode.OUTPUT_CONFLICT, conflict.getErrorCode()); unchanged(changedEvidence, snapshot(isolated));
        }
    }

    private record Session(int backend, long transaction) {}
    private record Outcome(String value, Object errorCode, Session session, List<String> trace) {}
    private record RaceResult(List<Outcome> outcomes, Map<String, List<String>> firstCommit) {}
    private Outcome observed(Supplier<String> action, CountDownLatch entered, CountDownLatch returned,
                             CountDownLatch release, AtomicReference<Session> published,
                             CountDownLatch acquired, CountDownLatch continueAfterAcquired, boolean waitForJob) {
        List<String> trace = new ArrayList<>(); Session[] session = new Session[1];
        AtomicBoolean firstAcquisition = new AtomicBoolean();
        LOCK_OBSERVER.set(event -> {
            trace.add(event);
            // 취소가 먼저 Job을 잠근 경우 후속 채택은 Project를 지나 Job 잠금까지 진행한다.
            if (waitForJob && !event.startsWith("job:")) return;
            if (entered != null && event.endsWith(":before")) entered.countDown();
            if (acquired != null && event.endsWith(":acquired") && firstAcquisition.compareAndSet(false, true)) {
                acquired.countDown(); await(continueAfterAcquired);
            }
        });
        try {
            String value = transaction().execute(status -> {
                bounds(); var row = jdbcTemplate.queryForMap("SELECT pg_backend_pid() AS backend, txid_current() AS tx_identity");
                session[0] = new Session(((Number) row.get("backend")).intValue(), ((Number) row.get("tx_identity")).longValue());
                published.set(session[0]);
                String result = action.get(); entityManager().flush();
                if (returned != null) returned.countDown(); if (release != null) await(release);
                return result;
            });
            return new Outcome(value, null, session[0], List.copyOf(trace));
        } catch (BusinessException failure) { return new Outcome(null, failure.getErrorCode(), session[0], List.copyOf(trace)); }
        finally { LOCK_OBSERVER.remove(); }
    }
    private static void await(CountDownLatch latch) {
        try { require(latch.await(12, TimeUnit.SECONDS), "경쟁 gate 시간 초과: UNKNOWN+STOP"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException("경쟁 gate 중단: UNKNOWN+STOP", failure); }
    }
    private void verifyHeldLock(String table, long id) throws SQLException {
        try (Connection connection = settings.open()) {
            connection.setAutoCommit(false);
            Throwable primary = null;
            try (var statement = connection.prepareStatement("SELECT id FROM " + settings.table(table) + " WHERE id=? FOR UPDATE NOWAIT")) {
                statement.setQueryTimeout(3); statement.setLong(1, id);
                SQLException failure = assertThrows(SQLException.class, statement::executeQuery);
                assertEquals("55P03", failure.getSQLState());
            } catch (SQLException | RuntimeException | Error failure) { primary = failure; throw failure; }
            finally {
                try { connection.rollback(); }
                catch (SQLException cleanup) { if (primary != null) primary.addSuppressed(cleanup); else throw cleanup; }
            }
        }
    }
    /** OS 프로세스를 조회하지 않는다. 같은 DB/사용자/실행의 두 backend만 관측한다. */
    private void awaitDatabaseBlocking(Session holder, Session waiter) throws Exception {
        require(holder != null && waiter != null && holder.backend() != waiter.backend(), "독립 DB 세션이 필요합니다.");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try (Connection connection = settings.open(); var statement = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_stat_activity w JOIN pg_stat_activity h ON h.pid=?
                    WHERE w.pid=? AND w.datname=? AND w.usename=? AND w.application_name=?
                      AND h.datname=w.datname AND h.usename=w.usename AND h.application_name=w.application_name
                      AND w.state='active' AND w.wait_event_type='Lock'
                      AND ?=ANY(pg_blocking_pids(w.pid))
                      AND EXISTS (SELECT 1 FROM pg_locks l WHERE l.pid=w.pid AND NOT l.granted
                                  AND l.locktype IN ('transactionid','tuple'))
                )
                """)) {
            connection.setReadOnly(true); statement.setQueryTimeout(2);
            statement.setInt(1, holder.backend()); statement.setInt(2, waiter.backend());
            statement.setString(3, settings.database()); statement.setString(4, settings.user());
            statement.setString(5, PROFILE); statement.setInt(6, holder.backend());
            while (System.nanoTime() < deadline) {
                try (var result = statement.executeQuery()) { if (result.next() && result.getBoolean(1)) return; }
                try { Thread.sleep(10); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw failure; }
            }
        }
        throw new IllegalStateException("해당 row-lock blocking을 관측하지 못했습니다: UNKNOWN+STOP");
    }
    private RaceResult race(Fixture fixture, Supplier<String> first, Supplier<String> second, boolean projectLocked) throws Exception {
        CountDownLatch firstReturned = new CountDownLatch(1), release = new CountDownLatch(1), secondEntered = new CountDownLatch(1);
        CountDownLatch secondAcquired = new CountDownLatch(1), continueSecond = new CountDownLatch(1);
        AtomicReference<Session> firstSession = new AtomicReference<>(), secondSession = new AtomicReference<>();
        ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "rg159-owned-db-test"); thread.setDaemon(true); return thread;
        });
        Throwable primary = null;
        try {
            Future<Outcome> a = executor.submit(() -> observed(first, null, firstReturned, release, firstSession, null, null, false));
            await(firstReturned);
            verifyHeldLock("job", fixture.job()); if (projectLocked) verifyHeldLock("project", fixture.project());
            Future<Outcome> b = executor.submit(() -> observed(second, secondEntered, null, null, secondSession, secondAcquired, continueSecond, !projectLocked));
            await(secondEntered);
            awaitDatabaseBlocking(firstSession.get(), secondSession.get());
            assertFalse(b.isDone(), "선행 commit 전 후속 요청이 완료되면 안 됩니다."); release.countDown();
            Outcome one = a.get(30, TimeUnit.SECONDS);
            await(secondAcquired);
            // 후속 요청은 경합한 잠금을 획득한 직후 멈춘다. 선행 commit과 후속 효과를 분리한다.
            Map<String, List<String>> firstCommit = snapshot(fixture); continueSecond.countDown();
            Outcome two = b.get(30, TimeUnit.SECONDS);
            assertNotEquals(one.session().backend(), two.session().backend());
            assertNotEquals(one.session().transaction(), two.session().transaction());
            if (projectLocked) assertEquals(List.of("project:before", "project:acquired", "job:before", "job:acquired"), one.trace().subList(0, 4));
            return new RaceResult(List.of(one, two), firstCommit);
        } catch (Exception | Error failure) { primary = failure; throw failure;
        } finally {
            release.countDown(); continueSecond.countDown(); executor.shutdown();
            Exception cleanup = null;
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS))
                    cleanup = new IllegalStateException("DB thread 종료 UNKNOWN: 강제 종료·재시도 금지");
            } catch (InterruptedException failure) { Thread.currentThread().interrupt(); cleanup = failure; }
            if (cleanup != null) {
                stopped.set(true);
                if (primary != null) primary.addSuppressed(cleanup); else throw cleanup;
            }
        }
    }

    @Test void db2IndependentTransactionsKeepOneWinner() throws Exception {
        for (boolean same : List.of(true, false)) {
            Fixture fixture = seed(!same); Candidate second = same ? fixture.first() : fixture.second();
            var before = snapshot(fixture);
            RaceResult race = race(fixture, () -> adopt(fixture.first()), () -> adopt(second), true);
            List<Outcome> results = race.outcomes();
            assertEquals("ACCEPTED", results.getFirst().value());
            assertEquals(same ? "ACCEPTED" : "ALREADY_COMPLETED", results.get(1).value());
            assertNull(results.getFirst().errorCode()); assertNull(results.get(1).errorCode());
            var rows = snapshot(fixture).get("render_output"); assertEquals(1, rows.size());
            assertEquals(fixture.first().transfer().toString(), JSON.readTree(rows.getFirst()).path("result_transfer_id").asString());
            adoptionChangesOnly(fixture, before, race.firstCommit());
            unchanged(race.firstCommit(), snapshot(fixture));
        }
    }

    @Test void db3CancelAndAdoptRespectCommitOrderAndRejectStaleFixtures() throws Exception {
        Fixture cancelFirst = seed(false);
        var beforeCancel = snapshot(cancelFirst);
        var cancelled = race(cancelFirst, () -> { cancellationService.cancel(cancelFirst.job()); return "REQUESTED"; },
                () -> adopt(cancelFirst.first()), false);
        assertEquals("REQUESTED", cancelled.outcomes().getFirst().value()); assertEquals("CANCELLED", cancelled.outcomes().get(1).value());
        assertTrue(snapshot(cancelFirst).get("render_output").isEmpty());
        for (String table : beforeCancel.keySet()) {
            if (table.equals("job")) unchangedExcept(beforeCancel.get(table).getFirst(), cancelled.firstCommit().get(table).getFirst(), List.of("status"));
            else assertTrue(beforeCancel.get(table).equals(cancelled.firstCommit().get(table)), "취소의 예상 밖 변화: " + table);
        }
        assertEquals("CANCELLING", row(cancelled.firstCommit().get("job").getFirst()).get("status"));
        unchanged(cancelled.firstCommit(), snapshot(cancelFirst));
        Fixture adoptFirst = seed(false);
        var beforeAdopt = snapshot(adoptFirst);
        var adopted = race(adoptFirst, () -> adopt(adoptFirst.first()),
                () -> { cancellationService.cancel(adoptFirst.job()); return "REQUESTED"; }, true);
        assertEquals("ACCEPTED", adopted.outcomes().getFirst().value()); assertEquals(JobErrorCode.JOB_CANCEL_NOT_ALLOWED, adopted.outcomes().get(1).errorCode());
        assertEquals(1, snapshot(adoptFirst).get("render_output").size());
        adoptionChangesOnly(adoptFirst, beforeAdopt, adopted.firstCommit());
        unchanged(adopted.firstCommit(), snapshot(adoptFirst));
        // 다음 두 조건은 순차 DB fixture다. 실제 retry 서비스·삭제 Worker 경합의 증거가 아니다.
        Fixture stale = seed(false);
        transaction().executeWithoutResult(status -> { bounds(); jdbcTemplate.update("UPDATE " + settings.table("task") + " SET execution_round=2 WHERE id=?", stale.task()); });
        var beforeStale = snapshot(stale); assertEquals("ROUND_CHANGED", committed(() -> adopt(stale.first()))); unchanged(beforeStale, snapshot(stale));
        Fixture deleting = seed(false);
        transaction().executeWithoutResult(status -> { bounds(); entityManager().find(Project.class, deleting.project()).requestDeletion(NOW); entityManager().flush(); });
        var beforeDeletion = snapshot(deleting);
        BusinessException failure = assertThrows(BusinessException.class, () -> committed(() -> adopt(deleting.first())));
        assertEquals(ProjectErrorCode.PROJECT_DELETING, failure.getErrorCode()); unchanged(beforeDeletion, snapshot(deleting));
    }

    @Test void db4DeferredCommitFailureRollsBackAllDomainRows() throws Exception {
        require(settings.run().equals(required("RG159_PG_DDL_APPROVAL")), "task 한정 trigger DDL의 별도 실행 승인이 필요합니다.");
        Fixture fixture = seed(false); String suffix = UUID.randomUUID().toString().replace("-", "");
        String function = settings.table("reject_adoption_" + suffix), trigger = "reject_adoption_" + suffix;
        transaction().executeWithoutResult(status -> {
            bounds(); jdbcTemplate.execute("CREATE FUNCTION " + function + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '검증용 후보 채택 커밋 실패' USING ERRCODE='P0001'; END; $$");
            jdbcTemplate.execute("CREATE CONSTRAINT TRIGGER " + trigger + " AFTER INSERT ON " + settings.table("render_output")
                    + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.task_id = " + fixture.task() + ") EXECUTE FUNCTION " + function + "()");
        });
        var before = snapshot(fixture); AtomicBoolean methodReturnedAndFlushed = new AtomicBoolean();
        RuntimeException failure = assertThrows(RuntimeException.class, () -> transaction().executeWithoutResult(status -> {
            bounds(); assertEquals("ACCEPTED", adopt(fixture.first())); entityManager().flush(); methodReturnedAndFlushed.set(true);
        }));
        assertTrue(methodReturnedAndFlushed.get(), "서비스·flush 이후 실제 commit 경계에서 실패해야 합니다.");
        boolean expectedState = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof SQLException sql && "P0001".equals(sql.getSQLState())) expectedState = true;
        assertTrue(expectedState, "다른 DB 오류를 의도된 rollback 증거로 인정하지 않습니다.");
        unchanged(before, snapshot(fixture));
        // 소유 trigger/function/fixture는 보존한다. 해제·재채택·DROP은 별도 승인 범위다.
    }
}
