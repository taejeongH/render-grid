package io.rendergrid.server.diagnostics;

import io.rendergrid.server.common.config.MetadataProperties;
import io.rendergrid.server.common.config.ProjectUploadProperties;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.domain.project.dto.ProjectBlendFile;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectAnalysisUseService;
import io.rendergrid.server.domain.project.service.ProjectService;
import io.rendergrid.server.domain.project.service.ProjectStorage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

/** 새 검증 루트에서만 제품 메서드를 호출하고 명시적 테스트 대역 경계에서 멈추는 전용 자식 JVM이다. */
public final class FileOwnershipBoundaryProbe {
    private FileOwnershipBoundaryProbe() {}

    private static void pause(Path root) throws Exception {
        Files.writeString(root.resolve("ready.json"), "{\"pid\":" + ProcessHandle.current().pid() + "}");
        new CountDownLatch(1).await();
    }

    private static ProjectRepository repository(Function<Project, Project> save) {
        return (ProjectRepository) Proxy.newProxyInstance(ProjectRepository.class.getClassLoader(), new Class<?>[]{ProjectRepository.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "saveAndFlush" -> save.apply((Project) arguments[0]);
                    case "findByIdForUpdate" -> Optional.of(new Project("fixture", "fixture/archive.zip", Instant.now()));
                    default -> throw new UnsupportedOperationException("검증에서 허용하지 않은 Repository 호출입니다.");
                });
    }

    public static void main(String[] arguments) throws Exception {
        Path root = Path.of(arguments[1]).toAbsolutePath().normalize();
        String runId = arguments[2];
        if (!runId.matches("[a-f0-9]{32}") || !Files.readString(root.resolve(".issue133-probe")).equals(runId)) {
            throw new IllegalArgumentException("새 검증 루트 표식이 일치하지 않습니다.");
        }
        var properties = new RenderGridProperties(root.resolve("projects"), root.resolve("outputs"), root.resolve("analysis"), "never-executed-issue133");
        var storage = new ProjectStorage(properties, new ProjectUploadProperties(DataSize.ofMegabytes(1), DataSize.ofMegabytes(1), 10));
        String mode = arguments[0];
        if (mode.equals("staging")) {
            new OutputStorage(properties, new OutputValidator()).stage(new InputStream() {
                private boolean first = true;
                @Override public int read() { throw new UnsupportedOperationException("벌크 읽기만 허용합니다."); }
                @Override public int read(byte[] bytes, int offset, int length) {
                    try {
                        if (!first) pause(root);
                        first = false;
                        bytes[offset] = 1;
                        return 1;
                    } catch (Exception failure) { throw new IllegalStateException("수신 대역 중단", failure); }
                }
            });
            return;
        }
        if (mode.equals("project")) {
            var manager = new PlatformTransactionManager() {
                @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
                    try { pause(root); } catch (Exception failure) { throw new IllegalStateException("트랜잭션 진입 대역 중단", failure); }
                    throw new AssertionError("일시 정지가 해제될 수 없습니다.");
                }
                @Override public void commit(TransactionStatus status) { throw new AssertionError(); }
                @Override public void rollback(TransactionStatus status) { throw new AssertionError(); }
            };
            new ProjectService(repository(project -> { throw new AssertionError("DB 저장 전에 정지해야 합니다."); }), storage, manager).uploadProject(upload());
            return;
        }
        String url = System.getenv("TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/rendergrid_issue133_" + runId)) {
            throw new IllegalArgumentException("전용 검증 DB 주소가 일치하지 않습니다.");
        }
        var dataSource = new DriverManagerDataSource(url, "postgres", System.getenv("TEST_DB_PASSWORD"));
        var delegate = new DataSourceTransactionManager(dataSource);
        if (mode.equals("metadata")) {
            var jdbc = new JdbcTemplate(dataSource) {
                @Override public int update(String sql, Object... values) {
                    int count = super.update(sql, values);
                    if (sql.contains("phase = 'LAUNCHING'")) {
                        try { pause(root); } catch (Exception failure) { throw new IllegalStateException("분석 기동 대역 중단", failure); }
                    }
                    return count;
                }
            };
            var useService = new ProjectAnalysisUseService(repository(project -> project), jdbc, delegate);
            var resourceLoader = new DefaultResourceLoader() {
                @Override public Resource getResource(String location) { return new ByteArrayResource("# 실행하지 않는 분석 fixture".getBytes()); }
            };
            new BlenderMetadataAnalyzer(properties, new MetadataProperties(Duration.ofSeconds(60), "fixture"), resourceLoader)
                    .analyze(new ProjectBlendFile(root, root.resolve("fixture.blend")), useService.open(1));
            return;
        }
        if (!mode.equals("commit-uncertain")) throw new IllegalArgumentException("알 수 없는 검증 모드입니다.");
        var jdbc = new JdbcTemplate(dataSource);
        var archive = new AtomicReference<String>();
        ProjectRepository projectRepository = repository(project -> {
            archive.set(project.getArchivePath());
            jdbc.update("INSERT INTO project(name, archive_path, created_at) VALUES ('ambiguous-fixture', ?, now())", project.getArchivePath());
            return project;
        });
        var manager = new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return delegate.getTransaction(definition); }
            @Override public void commit(TransactionStatus status) {
                delegate.commit(status);
                throw new IllegalStateException("실제 커밋 성공 뒤 응답 불확실성을 모사한 테스트 예외입니다.");
            }
            @Override public void rollback(TransactionStatus status) { delegate.rollback(status); }
        };
        try { new ProjectService(projectRepository, storage, manager).uploadProject(upload()); }
        catch (IllegalStateException failure) {
            long count = jdbc.queryForObject("SELECT count(*) FROM project WHERE archive_path = ?", Long.class, archive.get());
            System.out.println(JsonMapper.builder().build().writeValueAsString(Map.of("fault", "POST_COMMIT_EXCEPTION_DOUBLE",
                    "committedRows", count, "archiveExists", Files.exists(properties.projectsDirectory().resolve(archive.get())))));
        }
    }

    private static MockMultipartFile upload() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("fixture.blend"));
            zip.write("파일 저장 경계만 검증하는 소형 fixture".getBytes());
            zip.closeEntry();
        }
        return new MockMultipartFile("file", "fixture.zip", "application/zip", bytes.toByteArray());
    }
}
