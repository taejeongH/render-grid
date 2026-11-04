package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class OutputStorage {
    private static final String LOGS_DIRECTORY = "attempt-logs";
    private final Path outputsDirectory;

    public OutputStorage(RenderGridProperties renderGridProperties) {
        outputsDirectory = renderGridProperties.outputsDirectory().toAbsolutePath().normalize();
    }

    /**
     * 네트워크 본문을 요청별 임시 파일에 저장하고 디스크에 반영한 뒤 검증 단계로 넘긴다.
     * 전송 실패 시 이 요청의 파일만 정리한다.
     */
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
    /**
     * 호출자가 Job을 잠근 상태에서 검증한 임시 파일을 원자적으로 Attempt 경로에 보관한다.
     * 기존 파일과 같으면 재전송 성공으로 취급하고 바이트가 다르면 충돌로 거부한다.
     */
    public void install(long attemptId, Path staged) throws IOException {
        Path target = file(attemptId);
        Files.createDirectories(target.getParent());
        if (Files.exists(target)) {
            if (Files.mismatch(staged, target) != -1) throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
        } else {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    /**
     * 확정 전후에 공통으로 사용하는 Attempt별 비공개 원본 경로를 계산한다.
     */
    public Path file(long attemptId) { return outputsDirectory.resolve(relativePath(attemptId)); }
    /**
     * 원본과 분리된 버전별 미리보기 경로를 계산하며 경로의 심볼릭 링크를 거부한다.
     */
    public Path previewFile(long attemptId, long outputId) throws IOException {
        Path target = outputsDirectory.resolve(attemptDirectory(attemptId)).resolve("previews/v1/" + outputId + ".png");
        for (Path current = target; !current.equals(outputsDirectory); current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IOException("미리보기 경로에 심볼릭 링크를 사용할 수 없습니다.");
        }
        return target;
    }
    /**
     * DB에 등록된 결과 경로를 읽기 전에 정규화 경로와 실제 경로가 저장소 내부인지 확인한다.
     */
    public Path confirmedFile(String storagePath) throws IOException {
        Path file = outputsDirectory.resolve(storagePath).normalize();
        if (!file.startsWith(outputsDirectory) || !file.toRealPath().startsWith(outputsDirectory.toRealPath())) {
            throw new IOException("결과 파일이 저장소 범위를 벗어났습니다.");
        }
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) throw new IOException("결과 파일을 읽을 수 없습니다.");
        return file;
    }
    /**
     * 재전송과 DB 등록에서 동일하게 사용할 Attempt별 원본 상대 경로를 반환한다.
     */
    public String relativePath(long attemptId) { return attemptDirectory(attemptId) + "/result"; }

    private String attemptDirectory(long attemptId) { return "attempt-results/" + attemptId; }
    private String relativeLogPath(long attemptId) { return LOGS_DIRECTORY + "/" + attemptId + ".log"; }
    private String temporaryLogPrefix(long attemptId) { return attemptId + "-"; }
    public Path logsDirectory() { return outputsDirectory.resolve(LOGS_DIRECTORY); }
    public Path logFile(long attemptId) { return outputsDirectory.resolve(relativeLogPath(attemptId)); }

    /**
     * 확정 로그와 같은 디렉터리에 삭제 시 Attempt를 식별할 수 있는 임시 파일을 만든다.
     */
    public Path createTemporaryLog(long attemptId) throws IOException {
        Files.createDirectories(logsDirectory());
        return Files.createTempFile(logsDirectory(), temporaryLogPrefix(attemptId), ".tmp");
    }

    /**
     * 확정 여부와 관계없이 원본·캐시 디렉터리와 로그를 기존 정리 목록 형식으로 반환한다.
     * 공용 업로드 임시 파일은 소유 Attempt를 식별할 수 없어 포함하지 않는다.
     */
    public List<String> attemptCleanupPaths(long attemptId) throws IOException {
        List<String> paths = new ArrayList<>();
        paths.add(attemptDirectory(attemptId));
        paths.add(relativeLogPath(attemptId));
        try (var files = Files.newDirectoryStream(logsDirectory(), temporaryLogPrefix(attemptId) + "*.tmp")) {
            for (Path file : files) paths.add(outputsDirectory.relativize(file).toString().replace('\\', '/'));
        } catch (NoSuchFileException missing) {
            // 로그 저장 전에도 원본 디렉터리와 확정 로그는 정리 대상으로 유지한다.
        }
        return paths;
    }

    /**
     * 요청 임시 파일을 제거하며 주된 실패가 있으면 정리 오류를 suppressed로 보존한다.
     */
    public void discard(Path path, Throwable failure) throws IOException {
        try { Files.deleteIfExists(path); }
        catch (IOException cleanupFailure) {
            if (failure == null) throw cleanupFailure;
            failure.addSuppressed(cleanupFailure);
        }
    }
}
