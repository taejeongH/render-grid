package io.rendergrid.worker;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.Map;
import java.util.HashMap;
import java.util.zip.CRC32;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipFile;

final class ProjectWorkspace {
    static final long MAX_ARCHIVE_BYTES = 5L * 1024 * 1024 * 1024;
    static final long MAX_EXPANDED_BYTES = 25L * 1024 * 1024 * 1024;

    private ProjectWorkspace() {}

    /**
     * 서버에서 내려받은 ZIP도 로컬 작업 공간에서 다시 검증해 해제한다.
     * 경로·링크·대소문자 충돌·실제 해제 크기·CRC를 검사하고 할당받은 blend가 실제 존재해야 실행한다.
     */
    static Path extract(Path archive, Path directory, String blendFile) throws IOException {
        Files.createDirectory(directory);
        long expanded = 0;
        int count = 0;
        Set<String> explicit = new HashSet<>();
        // 대소문자 차이와 파일·디렉터리 충돌은 OS와 관계없이 거부한다.
        Set<String> fileNames = new HashSet<>();
        Map<String, String> spellings = new HashMap<>();
        try (ZipFile zip = ZipFile.builder().setPath(archive).get()) {
            var entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (++count > 10000) throw new InvalidProjectException("프로젝트 ZIP 항목 수 제한을 초과했습니다.");
                String name = entry.getName();
                String relative = entry.isDirectory() && name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
                validateRelativePath(relative);
                String folded = relative.toLowerCase(Locale.ROOT);
                if (!explicit.add(folded)) throw new InvalidProjectException("프로젝트 ZIP 경로가 중복됩니다.");
                String prefix = "";
                String[] parts = relative.split("/");
                for (int i = 0; i < parts.length; i++) {
                    prefix = prefix.isEmpty() ? parts[i] : prefix + "/" + parts[i];
                    String key = prefix.toLowerCase(Locale.ROOT);
                    String previous = spellings.putIfAbsent(key, prefix);
                    if ((previous != null && !previous.equals(prefix)) || (i < parts.length - 1 && fileNames.contains(key))) {
                        throw new InvalidProjectException("프로젝트 ZIP 경로가 충돌합니다.");
                    }
                }
                if (!entry.isDirectory()) {
                    if (spellings.keySet().stream().anyMatch(key -> key.startsWith(folded + "/"))) {
                        throw new InvalidProjectException("프로젝트 ZIP 파일과 디렉터리가 충돌합니다.");
                    }
                    fileNames.add(folded);
                }
                int type = entry.getUnixMode() & UnixStat.FILE_TYPE_FLAG;
                if (entry.isUnixSymlink() || (type != 0 && type != UnixStat.FILE_FLAG && type != UnixStat.DIR_FLAG)
                        || !zip.canReadEntryData(entry) || entry.getSize() < 0 || entry.getCrc() < 0) {
                    throw new InvalidProjectException("지원하지 않거나 손상된 프로젝트 ZIP 항목입니다.");
                }
                Path target = directory.resolve(relative).normalize();
                if (!target.startsWith(directory)) throw new InvalidProjectException("프로젝트 ZIP 경로가 작업 공간을 벗어납니다.");
                if (entry.isDirectory()) {
                    if (entry.getSize() != 0) throw new InvalidProjectException("프로젝트 ZIP 디렉터리 데이터가 유효하지 않습니다.");
                    Files.createDirectories(target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                CRC32 crc = new CRC32();
                long written;
                try (InputStream input = zip.getInputStream(entry); OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                    written = copy(input, output, MAX_EXPANDED_BYTES - expanded, crc);
                }
                if (written != entry.getSize() || crc.getValue() != entry.getCrc()) throw new InvalidProjectException("프로젝트 ZIP 크기 또는 CRC가 일치하지 않습니다.");
                expanded += written;
            }
        }
        validateRelativePath(blendFile);
        Path blendPath = directory.resolve(blendFile).normalize();
        if (!blendFile.toLowerCase(Locale.ROOT).endsWith(".blend") || !Files.isRegularFile(blendPath)) throw new InvalidProjectException("선택한 Blender 파일이 프로젝트에 없습니다.");
        return blendPath;
    }

    /**
     * 다운로드와 해제의 실제 복사량을 제한하고 인터럽트를 검사해 취소된 준비 작업을 중단한다.
     */
    static long copy(InputStream input, OutputStream output, long limit, CRC32 crc) throws IOException {
        byte[] buffer = new byte[65536];
        long total = 0;
        for (int read; (read = input.read(buffer)) != -1;) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("프로젝트 준비가 중단되었습니다.");
            if (read > limit - total) throw new InvalidProjectException("프로젝트 파일 크기 제한을 초과했습니다.");
            output.write(buffer, 0, read);
            if (crc != null) crc.update(buffer, 0, read);
            total += read;
        }
        return total;
    }

    /**
     * 운영체제에 따라 의미가 바뀌는 예약 이름·상위 경로·특수 문자를 거부한다.
     */
    private static void validateRelativePath(String name) throws IOException {
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.endsWith(".") || part.endsWith(" ")
                    || part.chars().anyMatch(ch -> Character.isISOControl(ch) || "\\:*?\"<>|".indexOf(ch) >= 0)
                    || part.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?")) {
                throw new InvalidProjectException("프로젝트 내부 상대 경로가 유효하지 않습니다.");
            }
        }
    }
}
