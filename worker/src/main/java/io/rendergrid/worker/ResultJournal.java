package io.rendergrid.worker;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Optional;
import tools.jackson.databind.json.JsonMapper;

/** 전용 복구 디렉터리에서만 파일을 찾으며 실패한 제출의 원본과 진행 상태를 보존한다. */
final class ResultJournal {
    record Entry(AssignedTask task, long workerId, String directoryName, String phase,
                 Long processId, Instant processStartedAt, String fileFormat, long fileSize, String sha256) {
        @Override public String toString() { return "Entry[attemptId=" + task.attemptId() + ", phase=" + phase + "]"; }
    }
    private final Path root;
    @FunctionalInterface interface AtomicReplace { void move(Path source, Path target) throws IOException; }
    private final AtomicReplace atomicReplace;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    ResultJournal(Path workDirectory) throws IOException {
        this(workDirectory, (source, target) -> Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
    }
    ResultJournal(Path workDirectory, AtomicReplace atomicReplace) throws IOException {
        this.atomicReplace = atomicReplace;
        root = workDirectory.resolve("result-recovery").toAbsolutePath().normalize();
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root)) throw new IOException("복구 디렉터리는 심볼릭 링크일 수 없습니다.");
        // 최초 복구 디렉터리 생성 자체도 보존해야 내부 파일의 fsync만 성공한 상태를 피할 수 있다.
        if (!System.getProperty("os.name").startsWith("Windows")) {
            try (FileChannel channel = FileChannel.open(root.getParent(), StandardOpenOption.READ)) { channel.force(true); }
        }
    }

    Path createDirectory(long attemptId) throws IOException { return Files.createTempDirectory(root, attemptId + "-"); }

    /** 같은 Attempt 재전달에는 최초 비밀값을 재사용한다. 실제 기동 기록은 절대로 새 실행으로 변환하지 않는다. */
    synchronized Entry receive(ReceivedTask task, long workerId) throws IOException {
        for (Entry entry : entries()) {
            if (entry.task().attemptId() != task.attemptId()) continue;
            AssignedTask original = entry.task();
            if (entry.workerId() != workerId || original.taskId() != task.taskId()
                    || !original.inputFingerprint().equals(task.inputFingerprint()) || original.executionRound() != task.executionRound()
                    || original.projectId() != task.projectId() || !original.blendFile().equals(task.blendFile())
                    || !original.sceneName().equals(task.sceneName()) || original.frameNumber() != task.frameNumber()
                    || !original.renderEngine().equals(task.renderEngine()) || !original.device().equals(task.device())) {
                throw new IOException("재전달 입력이 기존 수신 기록과 일치하지 않습니다.");
            }
            if (!List.of("RECEIVED_LOCAL", "ACK_CONFIRMED", "ABANDONED_BEFORE_LAUNCH").contains(entry.phase())) {
                throw new IOException("이미 기동한 Attempt를 다시 실행할 수 없습니다.");
            }
            return receiptPhase(entry, "RECEIVED_LOCAL");
        }
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        AssignedTask assigned = new AssignedTask(task.taskId(), task.attemptId(), task.projectId(), task.blendFile(),
                task.sceneName(), task.frameNumber(), task.renderEngine(), task.device(),
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), task.inputFingerprint(), task.executionRound());
        Path directory = createDirectory(task.attemptId());
        return receiptPhase(new Entry(assigned, workerId, directory.getFileName().toString(), "RECEIVED_LOCAL", null, null, null, 0, null), "RECEIVED_LOCAL");
    }

    Entry acknowledged(Entry entry) throws IOException { return receiptPhase(entry, "ACK_CONFIRMED"); }
    Entry abandonReceipt(Entry entry) throws IOException { return receiptPhase(entry, "ABANDONED_BEFORE_LAUNCH"); }

    private Entry receiptPhase(Entry entry, String phase) throws IOException {
        Entry next = new Entry(entry.task(), entry.workerId(), entry.directoryName(), phase, null, null, null, 0, null);
        write(next);
        return next;
    }

    Entry prepare(AssignedTask task, long workerId, Path directory) throws IOException {
        Entry entry = new Entry(task, workerId, directory.getFileName().toString(), "PREPARING", null, null, null, 0, null);
        write(entry);
        return entry;
    }

    Entry launch(Entry entry, Process process) throws IOException {
        Entry next = new Entry(entry.task(), entry.workerId(), entry.directoryName(), "RENDERING",
                process == null ? null : process.pid(), process == null ? null : process.info().startInstant().orElse(null), null, 0, null);
        write(next);
        return next;
    }

    Entry ready(Entry entry, String format) throws IOException {
        Path file = outputFile(entry, format);
        Entry next = new Entry(entry.task(), entry.workerId(), entry.directoryName(), "PENDING", entry.processId(),
                entry.processStartedAt(), format, Files.size(file), hash(file));
        write(next);
        return next;
    }

    Entry stopped(Entry entry) throws IOException {
        Entry next = new Entry(entry.task(), entry.workerId(), entry.directoryName(), "STOPPED", null, null, null, 0, null);
        write(next);
        return next;
    }

    Entry confirmedStop(Entry entry) throws IOException {
        Entry next = new Entry(entry.task(), entry.workerId(), entry.directoryName(), "STOP_CONFIRMED", null, null, null, 0, null);
        write(next);
        return next;
    }

    /** 실제 종료와 지정 대상 삭제 확인을 마친 기록만 보류하며 원본과 식별 정보를 보존한다. */
    Entry holdRemovedTarget(Entry entry) throws IOException {
        Entry held = new Entry(entry.task(), entry.workerId(), entry.directoryName(), "HELD_TARGET_REMOVED", entry.processId(),
                entry.processStartedAt(), entry.fileFormat(), entry.fileSize(), entry.sha256());
        write(held);
        return held;
    }

    /** 렌더 성공 진단까지 기록됐지만 제출 저널 게시 전에 재시작된 파일을 다시 찾는다. */
    Optional<Entry> recoverReady(Entry entry) throws IOException {
        Path diagnostic = directory(entry).resolve("execution.json");
        if (!Files.isRegularFile(diagnostic, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        var result = jsonMapper.readTree(diagnostic.toFile());
        if (!result.has("failureReason") || !result.get("failureReason").isNull()
                || !result.has("frame") || result.get("frame").intValue() != entry.task().frameNumber()
                || !result.has("engine") || !"CYCLES".equals(result.get("engine").stringValue())
                || !result.has("device") || !"CPU".equals(result.get("device").stringValue())) return Optional.empty();
        String format = result.has("fileFormat") ? result.get("fileFormat").stringValue() : "";
        if ("PNG".equals(format)) return Optional.of(ready(entry, "PNG"));
        if ("OPEN_EXR".equals(format) || "OPEN_EXR_MULTILAYER".equals(format)) return Optional.of(ready(entry, "EXR"));
        return Optional.empty();
    }

    List<Entry> entries() throws IOException {
        try (var directories = Files.list(root)) {
            var result = new ArrayList<Entry>();
            for (Path directory : directories.toList()) {
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) continue;
                Path file = directory.resolve("submission.json");
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) continue;
                if (Files.isSymbolicLink(file)) throw new IOException("복구 기록은 심볼릭 링크일 수 없습니다.");
                Entry entry = jsonMapper.readValue(file.toFile(), Entry.class);
                if (!directory(entry).equals(directory)) throw new IOException("복구 기록의 디렉터리가 일치하지 않습니다.");
                result.add(entry);
            }
            return result;
        }
    }

    void verify(Entry entry) throws IOException {
        Path file = output(entry);
        if (Files.isSymbolicLink(file) || Files.size(file) != entry.fileSize() || !hash(file).equals(entry.sha256())) {
            throw new IOException("보관 결과의 크기 또는 해시가 일치하지 않습니다.");
        }
    }

    /** 압력 기준은 엄격한 quota가 아니며 진행 중인 한 파일이 기준을 초과할 수 있다. */
    long retainedBytes() throws IOException {
        try (var paths = Files.walk(root)) {
            long bytes = 0;
            for (Path path : paths.toList()) {
                if (Files.isSymbolicLink(path)) throw new IOException("복구 보관 영역에 심볼릭 링크를 사용할 수 없습니다.");
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) bytes = Math.addExact(bytes, Files.size(path));
            }
            return bytes;
        }
    }

    Path directory(Entry entry) throws IOException {
        Path directory = root.resolve(entry.directoryName()).normalize();
        if (!directory.getParent().equals(root) || Files.isSymbolicLink(directory)) throw new IOException("복구 경로가 유효하지 않습니다.");
        return directory;
    }

    Path output(Entry entry) throws IOException {
        if (!"PNG".equals(entry.fileFormat()) && !"EXR".equals(entry.fileFormat())) throw new IOException("보관 결과 형식이 유효하지 않습니다.");
        return outputFile(entry, entry.fileFormat());
    }

    private Path outputFile(Entry entry, String format) throws IOException {
        Path outputDirectory = directory(entry).resolve("output");
        Path output = outputDirectory.resolve("result." + format.toLowerCase());
        if (Files.isSymbolicLink(outputDirectory) || Files.isSymbolicLink(output)) throw new IOException("결과 경로에 심볼릭 링크를 사용할 수 없습니다.");
        return output;
    }

    /** 서버의 확정된 처분 응답 뒤에만 전용 디렉터리를 정리한다. */
    void discard(Entry entry) throws IOException {
        Path directory = directory(entry);
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private void write(Entry entry) throws IOException {
        writeDocument(entry, "submission.json", jsonMapper.writeValueAsString(entry));
    }

    /** 제출 기록과 별도 영수증은 각각 원자적으로 저장한다. 두 파일의 동시 commit은 보장하지 않는다. */
    void writeReceipt(Entry entry, String purpose, String document) throws IOException {
        if (!List.of("NORMAL", "CANDIDATE").contains(purpose)) throw new IOException("전송 목적이 유효하지 않습니다.");
        writeDocument(entry, "s3-transfer-" + purpose + ".json", document);
    }
    /** 단일 PUT 영수증과 다른 파일에 Multipart 진행을 보존한다. */
    void writeMultipartReceipt(Entry entry,String purpose,String document)throws IOException{
        if(!List.of("NORMAL","CANDIDATE").contains(purpose))throw new IOException("전송 목적이 유효하지 않습니다.");
        writeDocument(entry,"s3-multipart-"+purpose+".json",document);
    }

    private void writeDocument(Entry entry, String name, String document) throws IOException {
        Path directory = directory(entry);
        Path staged = Files.createTempFile(directory, "submission-", ".tmp");
        try {
            Files.writeString(staged, document);
            try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE)) { channel.force(true); }
            atomicReplace.move(staged, directory.resolve(name));
            // Linux에서는 rename과 새 Attempt 디렉터리도 fsync한다. Windows JDK는 디렉터리 채널을 지원하지 않는다.
            if (!System.getProperty("os.name").startsWith("Windows")) {
                try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
                try (FileChannel channel = FileChannel.open(root, StandardOpenOption.READ)) { channel.force(true); }
            }
        } catch (IOException | RuntimeException failure) {
            try { Files.deleteIfExists(staged); } catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }

    private String hash(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65536];
                for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", failure); }
    }
}
