package io.rendergrid.server.domain.metadata.service;

import io.rendergrid.server.common.config.MetadataProperties;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.project.dto.ProjectBlendFile;
import io.rendergrid.server.domain.project.service.ProjectAnalysisUseService;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Comparator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import org.springframework.core.io.ResourceLoader;
import tools.jackson.databind.json.JsonMapper;

import static io.rendergrid.server.domain.metadata.exception.MetadataErrorCode.*;

@Component
public class BlenderMetadataAnalyzer {
    private final RenderGridProperties renderGridProperties;
    private final MetadataProperties metadataProperties;
    private final ResourceLoader resourceLoader;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public BlenderMetadataAnalyzer(RenderGridProperties renderGridProperties, MetadataProperties metadataProperties,
                                   ResourceLoader resourceLoader) {
        this.renderGridProperties = renderGridProperties;
        this.metadataProperties = metadataProperties;
        this.resourceLoader = resourceLoader;
    }

    /**
     * 검증된 프로젝트 내부 blend를 별도 Blender 프로세스로 열어 Scene과 에셋 진단을 조회한다.
     * 요청별 임시 공간으로 분석 결과를 분리하며 시간 초과·인터럽트에도 부모 프로세스를 종료한 뒤 정리한다.
     * 진단은 Job 생성 전 안내 정보이며 Worker가 실제 렌더 입력을 다시 검사한다.
     */
    public SceneMetadataResponse analyze(ProjectBlendFile input, ProjectAnalysisUseService.Session use) throws IOException {
        Path root = renderGridProperties.analysisDirectory().toAbsolutePath().normalize();
        Files.createDirectories(root);
        // 요청마다 독립 공간을 만들어 동시 조회와 재요청의 결과가 섞이지 않게 한다.
        try (Workspace workspace = new Workspace(Files.createTempDirectory(root, "metadata-"))) {
            Path script = workspace.path().resolve("analyze.py");
            try (var source = resourceLoader.getResource(metadataProperties.scriptLocation()).getInputStream()) {
                Files.copy(source, script);
            }
            Path result = workspace.path().resolve("result.json");
            Path log = workspace.path().resolve("process.log");
            String executable = renderGridProperties.blenderExecutable();
            Path executablePath = Path.of(executable);
            if (executablePath.isAbsolute() || executablePath.getNameCount() > 1) {
                executable = executablePath.toAbsolutePath().normalize().toString();
                if (Files.notExists(Path.of(executable))) throw new NoSuchFileException(executable);
                if (!Files.isExecutable(Path.of(executable))) throw new AccessDeniedException(executable);
            }
            Process process = use.launch(new ProcessBuilder(executable, "--background", "--factory-startup",
                    "--disable-autoexec", "--python-exit-code", "1", "--python", script.toString(), "--",
                    input.blendFile().toAbsolutePath().toString(), input.projectDirectory().toAbsolutePath().toString(),
                    result.toString())
                    .directory(workspace.path().toFile()).redirectErrorStream(true).redirectOutput(log.toFile()));
            try {
                if (!process.waitFor(metadataProperties.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                    stop(process);
                    throw new BusinessException(METADATA_ANALYSIS_TIMEOUT, processFailure(log, "Metadata 분석 제한 시간을 초과했습니다."));
                }
                if (use.isCancelled()) throw new BusinessException(ProjectErrorCode.PROJECT_DELETING);
                if (process.exitValue() != 0) throw processFailure(log, "Blender 분석 프로세스가 비정상 종료되었습니다.");
                if (!Files.isRegularFile(result)) throw processFailure(log, "Blender 분석 결과 파일이 없습니다.");
                var tree = jsonMapper.readTree(Files.readString(result, StandardCharsets.UTF_8));
                if ("INVALID_BLEND".equals(tree.path("status").asText())) {
                    throw new BusinessException(METADATA_INVALID_BLEND, processFailure(log, "Blender 파일을 읽을 수 없습니다."));
                }
                if (!"SUCCESS".equals(tree.path("status").asText())
                        || !tree.path("scenes").isArray() || !tree.path("diagnostics").isArray()) {
                    throw processFailure(log, "Blender 분석 결과 형식이 올바르지 않습니다.");
                }
                return new SceneMetadataResponse(
                        jsonMapper.convertValue(tree.get("scenes"), jsonMapper.getTypeFactory().constructCollectionType(
                                java.util.List.class, SceneMetadataResponse.Scene.class)),
                        jsonMapper.convertValue(tree.get("diagnostics"), jsonMapper.getTypeFactory().constructCollectionType(
                                java.util.List.class, SceneMetadataResponse.AssetDiagnostic.class)), tree.path("blenderVersion").asText(), scriptVersion(script));
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                if (use.isCancelled()) throw new BusinessException(ProjectErrorCode.PROJECT_DELETING, failure);
                throw new IOException("Metadata 분석 대기가 중단되었습니다.", failure);
            } finally {
                if (process.isAlive()) stop(process);
            }
        }
    }

    /** 실제 사용한 스크립트 내용의 버전을 저장해 재분석 결과의 출처를 구분한다. */
    private static String scriptVersion(Path script) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(script))); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", failure); }
    }

    /**
     * Blender 출력의 제한된 앞부분을 내부 예외에 보존하고 공개 오류 응답과 분리한다.
     */
    private static IOException processFailure(Path log, String message) throws IOException {
        // 분석 실패의 Blender 출력을 제한된 크기로 보존하며 HTTP 응답으로는 전달하지 않는다.
        try (var output = Files.newInputStream(log)) {
            return new IOException(message + System.lineSeparator()
                    + new String(output.readNBytes(16 * 1024), StandardCharsets.UTF_8));
        }
    }

    /**
     * 자식에 종료를 요청하고 부모 종료를 기다린 뒤 인터럽트 상태를 복구한다.
     */
    private static void stop(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        // 부모 프로세스의 종료를 확인한 뒤 임시 파일을 정리한다. 자식 종료 대기는 별도로 하지 않는다.
        boolean interrupted = false;
        while (process.isAlive()) {
            try { process.waitFor(); }
            catch (InterruptedException failure) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private record Workspace(Path path) implements AutoCloseable {
        /**
         * 분석 임시 파일을 자식부터 제거하며 복수 정리 실패를 함께 보존한다.
         */
        @Override public void close() throws IOException {
            try (var files = Files.walk(path)) {
                IOException failure = null;
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                    try { deleteFile(file); }
                    catch (IOException cleanupFailure) {
                        if (failure == null) failure = cleanupFailure;
                        else failure.addSuppressed(cleanupFailure);
                    }
                }
                if (failure != null) throw failure;
            }
        }

        /**
         * 프로세스 종료 직후의 파일 핸들 해제 지연을 제한적으로 재시도하고 인터럽트 상태를 유지한다.
         */
        private static void deleteFile(Path file) throws IOException {
            // Windows는 프로세스 종료 직후에도 로그 핸들 정리를 잠시 지연할 수 있다.
            IOException failure = null;
            boolean interrupted = Thread.interrupted();
            try {
                for (int attempt = 0; attempt < 5; attempt++) {
                    try { Files.delete(file); return; }
                    catch (FileSystemException cleanupFailure) {
                        if (failure == null) failure = cleanupFailure;
                        else failure.addSuppressed(cleanupFailure);
                        if (attempt < 4) {
                            try { Thread.sleep(50L * (attempt + 1)); }
                            catch (InterruptedException interruption) { interrupted = true; }
                        }
                    }
                }
                throw failure;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
