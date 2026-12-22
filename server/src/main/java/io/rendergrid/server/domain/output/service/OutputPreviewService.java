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
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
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
        return create(original, directory);
    }

    Preview create(Path original, Path directory) throws IOException {
        Files.createDirectories(directory);
        Preview preview = new Preview(Files.createTempDirectory(directory, "preview-"));
        Set<ProcessHandle> handles = new HashSet<>();
        try {
            Path script = preview.directory().resolve("preview.py");
            try (var input = new ClassPathResource("output/preview.py").getInputStream()) { Files.copy(input, script); }
            String executable = renderGridProperties.blenderExecutable();
            Path executablePath = Path.of(executable);
            if (executablePath.isAbsolute() || executablePath.getNameCount() > 1) {
                executable = executablePath.toAbsolutePath().normalize().toString();
            }
            Path log = preview.directory().resolve("process.log");
            ProcessBuilder builder = new ProcessBuilder(executable, "--background", "--factory-startup", "--disable-autoexec",
                    "--python-exit-code", "1", "--python", script.toString(), "--", original.toAbsolutePath().toString(),
                    preview.file().toString()).directory(preview.directory().toFile())
                    .redirectErrorStream(true);
            boolean staged = original.getParent() != null && original.getParent().equals(directory);
            if (staged) {
                for (String name : List.of("TMP", "TEMP", "TMPDIR")) {
                    builder.environment().put(name, preview.directory().toString());
                }
            }
            Path owner = preview.directory().resolve("blender.pids");
            PreviewOwner.write(preview.directory(), handles);
            Process process = builder.redirectOutput(staged ? ProcessBuilder.Redirect.DISCARD
                    : ProcessBuilder.Redirect.to(log.toFile())).start();
            handles.add(process.toHandle());
            try {
                long deadline = System.nanoTime() + timeout().toNanos();
                int saved = 0;
                do {
                    observe(handles);
                    if (handles.size() != saved) {
                        PreviewOwner.write(preview.directory(), handles);
                        saved = handles.size();
                    }
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                                diagnostic(log, "EXR 미리보기 제한 시간을 초과했습니다."));
                    }
                    if (process.waitFor(Math.min(left, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)) break;
                } while (true);
                // 부모가 정상 종료한 직후 보조 프로세스가 정리되는 시간도 같은 기한에 포함한다.
                while (process.exitValue() == 0 && handles.stream().anyMatch(ProcessHandle::isAlive)
                        && System.nanoTime() < deadline) {
                    observe(handles);
                    if (handles.size() != saved) {
                        PreviewOwner.write(preview.directory(), handles);
                        saved = handles.size();
                    }
                    Thread.sleep(25);
                }
                if (process.exitValue() != 0 || !Files.isRegularFile(preview.file()) || Files.size(preview.file()) == 0) {
                    throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                            diagnostic(log, "EXR 미리보기를 생성하지 못했습니다."));
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("EXR 미리보기 대기가 중단되었습니다.", failure);
            }
            if (handles.stream().anyMatch(ProcessHandle::isAlive)) {
                throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                        new IOException("Blender 하위 프로세스가 남아 있습니다."));
            }
            Files.delete(owner);
            return preview;
        } catch (IOException | RuntimeException | Error failure) {
            if (!handles.isEmpty()) {
                try { stop(handles); }
                catch (IOException | RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                    try {
                        PreviewOwner.write(preview.directory(), handles);
                    } catch (IOException marker) { failure.addSuppressed(marker); }
                    throw failure;
                }
            }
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
        if (Files.notExists(log)) return new IOException(message);
        try (var input = Files.newInputStream(log)) {
            return new IOException(message + System.lineSeparator() + new String(input.readNBytes(16384), StandardCharsets.UTF_8));
        }
    }

    /**
     * 부모 종료 후에도 이미 발견한 자식의 하위 프로세스를 추적한다.
     */
    private static void observe(Set<ProcessHandle> handles) {
        for (ProcessHandle handle : List.copyOf(handles)) {
            if (handle.isAlive()) handle.descendants().forEach(handles::add);
        }
    }

    private static void stop(Set<ProcessHandle> handles) throws IOException {
        observe(handles);
        for (ProcessHandle handle : handles) if (handle.isAlive()) handle.destroyForcibly();
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (handles.stream().anyMatch(ProcessHandle::isAlive)) {
                if (System.nanoTime() >= deadline) throw new IOException("Blender 종료를 확인하지 못했습니다.");
                int before = handles.size();
                observe(handles);
                if (handles.size() != before) {
                    for (var handle : handles) if (handle.isAlive()) handle.destroyForcibly();
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                interrupted |= Thread.interrupted();
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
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
