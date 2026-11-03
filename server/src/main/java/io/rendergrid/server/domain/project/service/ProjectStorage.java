package io.rendergrid.server.domain.project.service;

import io.rendergrid.server.common.config.ProjectUploadProperties;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.project.dto.StoredProjectFiles;
import io.rendergrid.server.domain.project.dto.ProjectBlendFile;
import static io.rendergrid.server.domain.project.exception.ProjectErrorCode.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.zip.CRC32;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

@Component
public class ProjectStorage {
    private final Path projectsDirectory;
    private final ProjectUploadProperties projectUploadProperties;

    public ProjectStorage(RenderGridProperties renderGridProperties, ProjectUploadProperties projectUploadProperties) {
        this.projectsDirectory = renderGridProperties.projectsDirectory().toAbsolutePath().normalize();
        this.projectUploadProperties = projectUploadProperties;
    }

    /**
     * 요청별 프로젝트 공간에 원본 ZIP과 검증한 해제 파일을 함께 보관한다.
     * 본문 크기·압축 해제 크기·항목 수를 제한하고 검증 실패 시 해당 요청의 공간을 정리한다.
     */
    public StoredProjectFiles storeProject(MultipartFile multipartFile) throws IOException {
        if (multipartFile.isEmpty()) throw new BusinessException(PROJECT_INVALID_ARCHIVE);
        if (multipartFile.getSize() > projectUploadProperties.maxArchiveSize().toBytes()) throw new BusinessException(PROJECT_LIMIT_EXCEEDED);
        Files.createDirectories(projectsDirectory);
        Path project = Files.createDirectory(projectsDirectory.resolve(UUID.randomUUID().toString()));
        try {
            Path archive = project.resolve("archive.zip");
            try (InputStream input = multipartFile.getInputStream();
                 OutputStream output = Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW)) {
                copyWithSizeLimit(input, output, projectUploadProperties.maxArchiveSize().toBytes(), null);
            }
            Path files = Files.createDirectory(project.resolve("files"));
            List<String> blends = extractProjectArchive(archive, files);
            return new StoredProjectFiles(projectsDirectory.relativize(archive).toString().replace('\\', '/'), blends);
        } catch (IOException | RuntimeException | Error failure) {
            discardProjectDirectory(project, failure);
            throw failure;
        }
    }

    /**
     * ZIP 형식과 실제 읽기 장애를 구분하며 항목을 검증해 선택 가능한 blend 목록을 만든다.
     * 항목 경로·유형·중복과 실제 해제 크기·CRC를 확인하며 정상 blend가 없으면 등록하지 않는다.
     */
    private List<String> extractProjectArchive(Path archive, Path files) throws IOException {
        try (var channel = new ZipReadChannel(Files.newByteChannel(archive, StandardOpenOption.READ))) {
            ZipFile opened;
            try {
                opened = ZipFile.builder().setSeekableByteChannel(channel).get();
            } catch (IOException | IllegalArgumentException failure) {
                throw new BusinessException(PROJECT_INVALID_ARCHIVE, failure);
            }
            try (ZipFile zip = opened) {
                return extractProjectArchive(zip, files);
            }
        }
    }

    /**
     * ZIP 형식과 실제 읽기 장애를 구분하며 항목을 검증해 선택 가능한 blend 목록을 만든다.
     * 항목 경로·유형·중복과 실제 해제 크기·CRC를 확인하며 정상 blend가 없으면 등록하지 않는다.
     */
    private List<String> extractProjectArchive(ZipFile zip, Path files) throws IOException {
        List<String> blends = new ArrayList<>();
        Map<String, String> spelling = new HashMap<>();
        Set<String> filePaths = new HashSet<>();
        Set<String> explicitPaths = new HashSet<>();
        long expanded = 0;
        int count = 0;
        var entries = zip.getEntries();
        while (entries.hasMoreElements()) {
            ZipArchiveEntry entry = entries.nextElement();
            if (++count > projectUploadProperties.maxEntries()) throw new BusinessException(PROJECT_LIMIT_EXCEEDED);
            String name = validateArchiveEntryName(entry.getName(), entry.isDirectory());
            validateArchivePathConflict(name, entry.isDirectory(), spelling, filePaths, explicitPaths);
            int type = entry.getUnixMode() & UnixStat.FILE_TYPE_FLAG;
            if (entry.isUnixSymlink() || (type != 0 && type != UnixStat.FILE_FLAG && type != UnixStat.DIR_FLAG)
                    || !zip.canReadEntryData(entry)) {
                throw new BusinessException(PROJECT_UNSUPPORTED_ARCHIVE_ENTRY);
            }
            if (entry.getSize() < 0 || entry.getCrc() < 0) {
                throw new BusinessException(PROJECT_INVALID_ARCHIVE);
            }
            if (entry.getSize() > projectUploadProperties.maxExpandedSize().toBytes() - expanded) throw new BusinessException(PROJECT_LIMIT_EXCEEDED);
            Path target = files.resolve(name).normalize();
            if (!target.startsWith(files)) throw new BusinessException(PROJECT_INVALID_ARCHIVE_PATH);
            if (entry.isDirectory()) {
                if (entry.getSize() != 0) throw new BusinessException(PROJECT_INVALID_ARCHIVE);
                Files.createDirectories(target);
                continue;
            }
            Files.createDirectories(target.getParent());
            CRC32 crc = new CRC32();
            long written;
            try (InputStream input = zip.getInputStream(entry);
                 OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS)) {
                written = copyArchiveEntry(input, output, projectUploadProperties.maxExpandedSize().toBytes() - expanded, crc);
            }
            if (written != entry.getSize() || crc.getValue() != entry.getCrc()) {
                throw new BusinessException(PROJECT_INVALID_ARCHIVE);
            }
            expanded += written;
            if (name.toLowerCase(Locale.ROOT).endsWith(".blend")) blends.add(name);
        }
        if (blends.isEmpty()) throw new BusinessException(PROJECT_BLEND_FILE_NOT_FOUND);
        return blends.stream().sorted().toList();
    }

    /**
     * 서버와 Worker의 운영체제가 달라도 안전하게 사용할 수 있는 ZIP 상대 경로만 허용한다.
     * 상위 경로·절대 경로·예약 이름과 경로 해석이 달라질 수 있는 문자를 거부한다.
     */
    private static String validateArchiveEntryName(String name, boolean isDirectory) {
        if (name == null || name.isEmpty() || name.startsWith("/") || name.contains("\\")) {
            throw new BusinessException(PROJECT_INVALID_ARCHIVE_PATH);
        }
        String result = isDirectory && name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        for (String part : result.split("/", -1)) {
            String base = part.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.endsWith(".") || part.endsWith(" ")
                    || part.chars().anyMatch(c -> c < 32 || "<>:\"|?*".indexOf(c) >= 0)
                    || base.matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")) {
                throw new BusinessException(PROJECT_INVALID_ARCHIVE_PATH);
            }
        }
        return result;
    }

    /**
     * 암묵적 부모 디렉터리까지 추적해 대소문자 및 파일·디렉터리 충돌을 해제 전에 거부한다.
     */
    private static void validateArchivePathConflict(String name, boolean isDirectory, Map<String, String> spelling,
                                          Set<String> files, Set<String> explicit) {
        String[] parts = name.split("/");
        String path = "";
        for (int i = 0; i < parts.length; i++) {
            path = path.isEmpty() ? parts[i] : path + "/" + parts[i];
            String key = path.toLowerCase(Locale.ROOT);
            String previous = spelling.putIfAbsent(key, path);
            boolean last = i == parts.length - 1;
            if ((previous != null && !previous.equals(path)) || files.contains(key)
                    || (last && !isDirectory && previous != null) || (last && !explicit.add(key))) {
                throw new BusinessException(PROJECT_ARCHIVE_PATH_CONFLICT);
            }
            if (last && !isDirectory) files.add(key);
        }
    }

    /**
     * 압축 데이터 읽기 오류만 잘못된 ZIP으로 분류하고 대상 디스크 쓰기 장애는 원래 I/O 오류로 유지한다.
     */
    private static long copyArchiveEntry(InputStream input, OutputStream output, long max, CRC32 crc) throws IOException {
        // ZIP 읽기 오류와 저장 디스크 쓰기 오류를 구분해 원인을 보존한다.
        return copyWithSizeLimit(new java.io.FilterInputStream(input) {
            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                try {
                    return in.read(bytes, offset, length);
                } catch (IOException failure) {
                    throw new BusinessException(PROJECT_INVALID_ARCHIVE, failure);
                }
            }
        }, output, max, crc);
    }

    /**
     * 신고된 ZIP 크기를 신뢰하지 않고 실제 복사 바이트로 상한과 선택적 CRC를 계산한다.
     */
    private static long copyWithSizeLimit(InputStream input, OutputStream output, long max, CRC32 crc) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (read > max - total) throw new BusinessException(PROJECT_LIMIT_EXCEEDED);
            output.write(buffer, 0, read);
            if (crc != null) crc.update(buffer, 0, read);
            total += read;
        }
        return total;
    }

    /**
     * 원본 ZIP을 다운로드하기 전에 보관 경로의 저장소 소속과 파일 존재를 검증한다.
     */
    public Path getProjectArchivePath(String storedPath) throws IOException {
        return resolveStoredArchivePath(storedPath, true);
    }

    /**
     * 해제 공간의 링크를 거부하고 실제 일반 파일 중 blend의 정규화된 상대 경로를 열거한다.
     */
    public List<String> getBlendFilePaths(String storedPath) throws IOException {
        Path files = resolveStoredArchivePath(storedPath, false).getParent().resolve("files");
        ensurePathIsNotSymbolicLink(files);
        try (var paths = Files.walk(files)) {
            List<Path> all = paths.toList();
            for (Path path : all) ensurePathIsNotSymbolicLink(path);
            return all.stream().filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .map(files::relativize).map(Path::toString).map(name -> name.replace('\\', '/'))
                    .filter(name -> name.toLowerCase(Locale.ROOT).endsWith(".blend")).sorted().toList();
        }
    }

    /**
     * 선택값이 보관 중인 blend 목록과 정확히 일치할 때만 분석에 사용할 경로를 반환한다.
     */
    public ProjectBlendFile getProjectBlendFile(String storedPath, String blendFile) throws IOException {
        // 업로드 시 검증한 상대 경로 목록과 정확히 일치하는 파일만 분석한다.
        if (blendFile == null || !getBlendFilePaths(storedPath).contains(blendFile)) {
            throw new BusinessException(PROJECT_BLEND_SELECTION_INVALID);
        }
        Path files = resolveStoredArchivePath(storedPath, false).getParent().resolve("files");
        return new ProjectBlendFile(files, files.resolve(blendFile));
    }

    /**
     * DB에 보관된 상대 경로도 다시 검증해 저장소 이탈과 링크 통과를 막는다.
     * 파일 정리·목록 조회에서는 ZIP 자체의 존재를 필수로 요구하지 않을 수 있다.
     */
    private Path resolveStoredArchivePath(String storedPath, boolean requireFile) throws IOException {
        Path relative;
        try {
            relative = Path.of(storedPath);
        } catch (InvalidPathException failure) {
            throw new IOException("보관된 프로젝트 경로가 올바르지 않습니다.", failure);
        }
        Path path = projectsDirectory.resolve(relative).normalize();
        if (relative.isAbsolute() || !path.startsWith(projectsDirectory) || path.equals(projectsDirectory)) {
            throw new IOException("보관된 프로젝트 경로가 저장 영역 밖에 있습니다.");
        }
        for (Path segment = path; !segment.equals(projectsDirectory); segment = segment.getParent()) ensurePathIsNotSymbolicLink(segment);
        if (requireFile && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("보관된 프로젝트 ZIP 파일이 없습니다.");
        }
        return path;
    }

    /**
     * 프로젝트 파일 접근이나 정리가 다른 경로로 연결되지 않도록 링크를 거부한다.
     */
    private static void ensurePathIsNotSymbolicLink(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("프로젝트 저장 영역의 링크 접근은 허용하지 않습니다.");
    }

    /**
     * DB 등록 실패 뒤 프로젝트 공간을 정리하고 정리 오류는 원래 실패에 추가한다.
     */
    public void discardProject(String storedPath, Throwable failure) {
        try {
            discardProjectDirectory(resolveStoredArchivePath(storedPath, false).getParent(), failure);
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    /**
     * 이 저장소가 만든 직계 프로젝트 디렉터리만 링크를 따라가지 않고 정리한다.
     * 정리 실패는 주된 업로드·등록 오류를 가리지 않도록 suppressed로 보존한다.
     */
    private void discardProjectDirectory(Path project, Throwable failure) {
        // 삭제 대상은 이 저장소가 생성한 프로젝트 디렉터리 하나로 제한한다.
        if (!project.getParent().equals(projectsDirectory) || project.equals(projectsDirectory)) {
            failure.addSuppressed(new IOException("프로젝트 정리 경로가 저장 영역 밖에 있습니다."));
            return;
        }
        try {
            Files.walkFileTree(project, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                    Files.delete(path);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path path, IOException error) throws IOException {
                    if (error != null) throw error;
                    Files.delete(path);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }
}
