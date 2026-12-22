package io.rendergrid.server.domain.job.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.S3PreviewCache;
import org.springframework.beans.factory.annotation.Autowired;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.util.List;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.attribute.BasicFileAttributes;
import org.springframework.stereotype.Component;

@Component
public class JobDeletionStorage {
    @Autowired
    private S3PreviewCache s3PreviewCache;
    private final Path projectsDirectory;
    private final Path outputsDirectory;
    private final OutputStorage outputStorage;

    public JobDeletionStorage(RenderGridProperties renderGridProperties, OutputStorage outputStorage) {
        this.outputStorage = outputStorage;
        projectsDirectory = renderGridProperties.projectsDirectory().toAbsolutePath().normalize();
        outputsDirectory = renderGridProperties.outputsDirectory().toAbsolutePath().normalize();
    }

    /**
     * 기록된 상대 경로만 저장소 내부에서 삭제하고 없는 대상은 정리 완료로 취급한다.
     * 저장소 루트 삭제와 부모 링크 통과를 막고 대상 트리 안의 링크도 따라가지 않는다.
     */
    public void delete(String storageKind, String relativePath) throws IOException {
        Path root = switch (storageKind) {
            case "PROJECT" -> projectsDirectory;
            case "OUTPUT" -> outputsDirectory;
            default -> throw new IOException("알 수 없는 삭제 저장소입니다.");
        };
        Path relative = Path.of(relativePath);
        Path target = root.resolve(relative).normalize();
        if (relative.isAbsolute() || !target.startsWith(root) || target.equals(root)) {
            throw new IOException("삭제 대상이 저장소 범위를 벗어났습니다.");
        }
        // 부모 링크를 통과하지 않고, 대상 트리의 링크도 따라가지 않는다.
        for (Path parent = target.getParent(); parent != null && parent.startsWith(root); parent = parent.getParent()) {
            if (Files.isSymbolicLink(parent)) throw new IOException("삭제 대상의 부모 경로에 링크가 있습니다.");
        }
        try { Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException missing) { return; }
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (s3PreviewCache != null && "OUTPUT".equals(storageKind) && file.getParent().endsWith("previews/v1/s3")) {
                    s3PreviewCache.delete(file);
                } else {
                    Files.deleteIfExists(file);
                }
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 파일 정리 목록에 사용할 Attempt별 경로는 생성·조회와 같은 저장소 규칙으로 계산한다.
     */
    public List<String> attemptCleanupPaths(long attemptId) throws IOException {
        return outputStorage.attemptCleanupPaths(attemptId);
    }
}
