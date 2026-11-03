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

    /**
     * 요청별 임시 공간의 별도 Blender로 EXR 표시용 PNG를 생성하고 원본은 변경하지 않는다.
     * 제한 시간·비정상 종료·인터럽트 시 프로세스를 정리하며 실패 원인과 임시 공간 정리 실패를 보존한다.
     * 성공한 임시 공간의 수명은 반환한 Preview를 닫는 호출자가 관리한다.
     */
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

    /**
     * EXR 표시용 변환이 요청을 무한히 점유하지 않도록 제한 시간을 제공한다.
     */
    Duration timeout() { return Duration.ofSeconds(60); }

    /**
     * 변환 실패 로그의 앞부분만 내부 원인 예외에 포함하며 클라이언트 메시지와 분리한다.
     */
    private static IOException diagnostic(Path log, String message) throws IOException {
        try (var input = Files.newInputStream(log)) {
            return new IOException(message + System.lineSeparator() + new String(input.readNBytes(16384), StandardCharsets.UTF_8));
        }
    }

    /**
     * 캡처한 자식 프로세스와 부모를 강제 종료하고 종료 확인 후 호출자의 인터럽트 상태를 복구한다.
     */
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
        /**
         * 변환 임시 공간을 자식부터 정리하며 여러 정리 실패도 누락하지 않고 보존한다.
         */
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

        /**
         * 프로세스 종료 직후 파일 핸들 해제가 지연되는 경우 짧게 재시도하고 인터럽트 상태를 유지한다.
         */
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
