package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import org.springframework.stereotype.Component;

@Component
public class OutputStorage {
    private final Path outputsDirectory;

    public OutputStorage(RenderGridProperties renderGridProperties) {
        outputsDirectory = renderGridProperties.outputsDirectory().toAbsolutePath().normalize();
    }

    public Path stage(InputStream input) throws IOException {
        Path stagingDirectory = outputsDirectory.resolve("attempt-results/staging");
        Files.createDirectories(stagingDirectory);
        Path staged = Files.createTempFile(stagingDirectory, "upload-", ".tmp");
        try {
            Files.copy(input, staged, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE)) { channel.force(true); }
            return staged;
        } catch (IOException | RuntimeException | Error failure) {
            discard(staged, failure);
            throw failure;
        }
    }

    // 호출자가 대상 Job을 잠근 상태에서 기존 파일의 덮어쓰기를 막는다.
    public void install(long attemptId, Path staged) throws IOException {
        Path target = file(attemptId);
        Files.createDirectories(target.getParent());
        if (Files.exists(target)) {
            if (Files.mismatch(staged, target) != -1) throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
        } else {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    public Path file(long attemptId) { return outputsDirectory.resolve(relativePath(attemptId)); }
    public String relativePath(long attemptId) { return "attempt-results/" + attemptId + "/result"; }

    public void discard(Path path, Throwable failure) throws IOException {
        try { Files.deleteIfExists(path); }
        catch (IOException cleanupFailure) {
            if (failure == null) throw cleanupFailure;
            failure.addSuppressed(cleanupFailure);
        }
    }
}
