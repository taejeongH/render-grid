package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

@Service
public class OutputPreviewService {
    private final RenderGridProperties renderGridProperties;

    public OutputPreviewService(RenderGridProperties renderGridProperties) {
        this.renderGridProperties = renderGridProperties;
    }

    public Preview create(Path original) throws IOException {
        Path directory = renderGridProperties.analysisDirectory().toAbsolutePath().normalize();
        Files.createDirectories(directory);
        Preview preview = new Preview(Files.createTempDirectory(directory, "preview-"));
        try {
            Path script = preview.directory().resolve("preview.py");
            try (var input = new ClassPathResource("output/preview.py").getInputStream()) { Files.copy(input, script); }
            String executable = renderGridProperties.blenderExecutable();
            Path executablePath = Path.of(executable);
            if (executablePath.isAbsolute() || executablePath.getNameCount() > 1) {
                executable = executablePath.toAbsolutePath().normalize().toString();
            }
            Path log = preview.directory().resolve("process.log");
            Process process = new ProcessBuilder(executable, "--background", "--factory-startup", "--disable-autoexec",
                    "--python-exit-code", "1", "--python", script.toString(), "--", original.toAbsolutePath().toString(),
                    preview.file().toString()).directory(preview.directory().toFile())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                if (!process.waitFor(timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                    stop(process);
                    throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                            diagnostic(log, "EXR 미리보기 제한 시간을 초과했습니다."));
                }
                if (process.exitValue() != 0 || !Files.isRegularFile(preview.file()) || Files.size(preview.file()) == 0) {
                    throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                            diagnostic(log, "EXR 미리보기를 생성하지 못했습니다."));
                }
                return preview;
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("EXR 미리보기 대기가 중단되었습니다.", failure);
            } finally {
                if (process.isAlive()) stop(process);
            }
        } catch (IOException | RuntimeException | Error failure) {
            try { preview.close(); } catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }

    Duration timeout() { return Duration.ofSeconds(60); }

    private static IOException diagnostic(Path log, String message) throws IOException {
        try (var input = Files.newInputStream(log)) {
            return new IOException(message + System.lineSeparator() + new String(input.readNBytes(16384), StandardCharsets.UTF_8));
        }
    }

    private static void stop(Process process) {
        var descendants = process.descendants().toList();
        process.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
        boolean interrupted = false;
        while (process.isAlive()) {
            try { process.waitFor(); } catch (InterruptedException failure) { interrupted = true; }
        }
        descendants.forEach(handle -> handle.onExit().join());
        if (interrupted) Thread.currentThread().interrupt();
    }

    public record Preview(Path directory) implements AutoCloseable {
        public Path file() { return directory.resolve("preview.png"); }
        @Override public void close() throws IOException {
            IOException failure = null;
            try (var files = Files.walk(directory)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                    try { delete(file); }
                    catch (IOException cleanupFailure) {
                        if (failure == null) failure = cleanupFailure; else failure.addSuppressed(cleanupFailure);
                    }
                }
            }
            if (failure != null) throw failure;
        }

        private static void delete(Path file) throws IOException {
            IOException failure = null;
            boolean interrupted = Thread.interrupted();
            try {
                // Windows의 프로세스 종료 직후 지연된 핸들 정리만 짧게 재시도한다.
                for (int attempt = 0; attempt < 5; attempt++) {
                    try { Files.delete(file); return; }
                    catch (FileSystemException cleanupFailure) {
                        if (failure == null) failure = cleanupFailure; else failure.addSuppressed(cleanupFailure);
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
