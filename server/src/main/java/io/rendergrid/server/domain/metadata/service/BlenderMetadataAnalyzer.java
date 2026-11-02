package io.rendergrid.server.domain.metadata.service;

import io.rendergrid.server.common.config.MetadataProperties;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.project.dto.ProjectBlendFile;
import io.rendergrid.server.domain.project.service.ProjectService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import org.springframework.core.io.ResourceLoader;
import tools.jackson.databind.json.JsonMapper;

import static io.rendergrid.server.domain.metadata.exception.MetadataErrorCode.*;

@Component
public class BlenderMetadataAnalyzer {
    private final RenderGridProperties renderGridProperties;
    private final MetadataProperties metadataProperties;
    private final ProjectService projectService;
    private final ResourceLoader resourceLoader;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public BlenderMetadataAnalyzer(RenderGridProperties renderGridProperties, MetadataProperties metadataProperties,
                                   ProjectService projectService, ResourceLoader resourceLoader) {
        this.renderGridProperties = renderGridProperties;
        this.metadataProperties = metadataProperties;
        this.projectService = projectService;
        this.resourceLoader = resourceLoader;
    }

    public SceneMetadataResponse analyze(long projectId, String blendFile) throws IOException {
        ProjectBlendFile input = projectService.getProjectBlendFile(projectId, blendFile);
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
            }
            Process process = new ProcessBuilder(executable, "--background", "--factory-startup",
                    "--disable-autoexec", "--python-exit-code", "1", "--python", script.toString(), "--",
                    input.blendFile().toAbsolutePath().toString(), input.projectDirectory().toAbsolutePath().toString(),
                    result.toString())
                    .directory(workspace.path().toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                if (!process.waitFor(metadataProperties.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                    stop(process);
                    throw new BusinessException(METADATA_ANALYSIS_TIMEOUT, processFailure(log, "Metadata 분석 제한 시간을 초과했습니다."));
                }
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
                                java.util.List.class, SceneMetadataResponse.AssetDiagnostic.class)));
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("Metadata 분석 대기가 중단되었습니다.", failure);
            } finally {
                if (process.isAlive()) stop(process);
            }
        }
    }

    private static IOException processFailure(Path log, String message) throws IOException {
        // 분석 실패의 Blender 출력을 제한된 크기로 보존하며 HTTP 응답으로는 전달하지 않는다.
        try (var output = Files.newInputStream(log)) {
            return new IOException(message + System.lineSeparator()
                    + new String(output.readNBytes(16 * 1024), StandardCharsets.UTF_8));
        }
    }

    private static void stop(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        // 종료를 확인한 후에만 임시 파일을 정리한다. 인터럽트 상태는 호출부에 유지한다.
        boolean interrupted = false;
        while (process.isAlive()) {
            try { process.waitFor(); }
            catch (InterruptedException failure) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private record Workspace(Path path) implements AutoCloseable {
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
