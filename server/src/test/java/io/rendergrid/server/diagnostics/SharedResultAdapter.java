package io.rendergrid.server.diagnostics;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.output.dto.CompleteOutputRequest;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 신뢰된 Worker와 격리 디렉터리 전용 PoC. 운영 API나 공유 디스크의 보안 경계가 아니다. */
public final class SharedResultAdapter {
    public record Notice(long workerId, String relativeReadyKey, ResultCandidateRequest result) {
        public Notice { if (workerId < 1 || result == null) throw invalid(); }
    }
    public record Prepared(String status, String relativePartKey, String relativeReadyKey) {}
    private final Path root;
    private final ResultCandidateService resultCandidateService;
    private final OutputStorage outputStorage;
    private final OutputService outputService;
    private final TransactionTemplate transactionTemplate;
    private final Map<String, Long> issued = new ConcurrentHashMap<>();
    public final ConcurrentLinkedQueue<Map<String, Object>> observations = new ConcurrentLinkedQueue<>();

    public SharedResultAdapter(Path root, ResultCandidateService resultCandidateService, OutputStorage outputStorage,
                               OutputService outputService, PlatformTransactionManager transactionManager) {
        this.root = root.toAbsolutePath().normalize(); this.resultCandidateService = resultCandidateService;
        this.outputStorage = outputStorage; this.outputService = outputService; this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public Prepared prepare(long attempt, String secret, Notice notice) throws IOException {
        if (attempt < 1 || notice.relativeReadyKey() != null || issued.size() >= 16) throw invalid();
        String status = resultCandidateService.check(attempt, secret, notice.result()).status();
        if (!List.of("NORMAL", "UPLOAD").contains(status)) return new Prepared(status, null, null);
        String prefix = "attempt-results/" + attempt + "/incoming/" + UUID.randomUUID().toString().replace("-", "");
        Path parent = root.resolve(prefix).getParent();
        safe(parent); Files.createDirectories(parent); safe(parent);
        String key = prefix + ".ready";
        issued.put(key, attempt);
        return new Prepared(status, prefix + ".part", key);
    }

    /** check가 획득한 Job Lock을 outer TX 끝까지 유지해 검증·설치·기존 확정을 직렬화한다. */
    public String finish(long attempt, String secret, Notice notice) throws IOException {
        String key = notice.relativeReadyKey();
        if (attempt < 1 || key == null || !key.matches("attempt-results/" + attempt + "/incoming/[a-f0-9]{32}\\.ready")
                || !Long.valueOf(attempt).equals(issued.get(key))) throw invalid();
        long begin = System.nanoTime();
        try {
            String result = transactionTemplate.execute(transaction -> {
                String decision = resultCandidateService.check(attempt, secret, notice.result()).status();
                if (!List.of("NORMAL", "UPLOAD").contains(decision)) return decision;
                try {
                    Path ready = root.resolve(key); safe(ready);
                    long verify = System.nanoTime();
                    verify(ready, notice.result()); record("verify", verify);
                    safe(outputStorage.file(attempt));
                    long install = System.nanoTime(); outputStorage.install(attempt, ready); record("publish", install);
                    long confirm = System.nanoTime();
                    if ("NORMAL".equals(decision)) outputService.complete(attempt, notice.workerId(), new CompleteOutputRequest(notice.result().fileFormat()));
                    else {
                        String adopted = resultCandidateService.adopt(attempt, secret, notice.result()).status();
                        if (!"ACCEPTED".equals(adopted)) throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
                    }
                    record("existing_complete_or_adopt", confirm);
                    return "ACCEPTED";
                } catch (IOException failure) { throw new UncheckedIOException(failure); }
            });
            observations.add(Map.of("operation", "transaction_with_commit", "elapsedMs", (System.nanoTime() - begin) / 1e6));
            return result;
        } catch (UncheckedIOException failure) { throw failure.getCause(); }
    }

    private void verify(Path file, ResultCandidateRequest result) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != result.fileSize()
                || !outputStorage.validate(file).equals(result.fileFormat()) || !sha(file).equals(result.sha256()))
            throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
    }

    /** 새 루트에서 링크/경로 이탈을 방어하지만 악의적 동시 교체·하드링크·열린 핸들은 보장하지 않는다. */
    void safe(Path path) throws IOException {
        Path target = path.toAbsolutePath().normalize();
        if (!target.startsWith(root)) throw invalid();
        for (Path current = target; current != null && current.startsWith(root); current = current.getParent()) {
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) continue;
            BasicFileAttributes attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (Files.isSymbolicLink(current) || attributes.isOther()
                    || !current.toRealPath(LinkOption.NOFOLLOW_LINKS).equals(current.toRealPath())) throw invalid();
        }
    }

    static String sha(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256이 없습니다.", failure); }
    }

    private void record(String operation, long begin) {
        observations.add(Map.of("operation", operation, "elapsedMs", (System.nanoTime() - begin) / 1e6,
                "outerTransactionActive", TransactionSynchronizationManager.isActualTransactionActive()));
    }
    private static BusinessException invalid() { return new BusinessException(CommonErrorCode.INVALID_REQUEST); }
}
