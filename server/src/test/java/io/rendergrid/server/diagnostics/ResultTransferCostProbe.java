package io.rendergrid.server.diagnostics;

import com.sun.management.OperatingSystemMXBean;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import tools.jackson.databind.json.JsonMapper;

/** DB를 시작하지 않고 실제 파일 저장 연산만 계측한다. API 완료·채택 성능으로 해석하지 않는다. */
public final class ResultTransferCostProbe {
    private static final long LIMIT = 4L * 1024 * 1024 * 1024;
    private static final AtomicLong IDS = new AtomicLong();
    private static final OperatingSystemMXBean OS = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<Map<String, Object>> ROWS = new ArrayList<>();
    private static final AtomicLong PEAK_HEAP = new AtomicLong();
    private static long deadline;
    private static Path root;
    private static OutputStorage storage;

    private ResultTransferCostProbe() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[1].matches("[a-f0-9]{32}")) throw new IllegalArgumentException("전용 루트와 run ID가 필요합니다.");
        root = Path.of(args[0]).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root) || !Files.readString(root.resolve(".issue134-owned")).equals(args[1]))
            throw new IllegalArgumentException("새 전용 루트 소유권 표식이 다릅니다.");
        Path outputs = root.resolve("outputs");
        Files.createDirectory(outputs);
        storage = new OutputStorage(new RenderGridProperties(root.resolve("projects"), outputs, root.resolve("analysis"), "unused"), new OutputValidator());
        deadline = System.nanoTime() + 180_000_000_000L;
        var sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(() -> PEAK_HEAP.accumulateAndGet(heap(), Math::max), 0, 10, java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            List<Path> inputs;
            try (var paths = Files.list(root.resolve("inputs"))) {
                inputs = paths.filter(path -> path.getFileName().toString().matches("(small|medium)\\.(png|exr)"))
                        .sorted().toList();
            }
            if (inputs.size() != 4) throw new IllegalArgumentException("전용 입력 4개가 필요합니다.");
            for (Path input : inputs) {
                if (!Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(input) || Files.size(input) > 20L * 1024 * 1024)
                    throw new IllegalArgumentException("입력 종류 또는 20MiB 상한이 유효하지 않습니다.");
                storage.validate(input);
                String expected = hash(input);
                for (int round = 1; round <= 3; round++) sequence(input, expected, round, 1);
                // 동시성 비용은 독립 Attempt 2개의 한 wave다. 순차3회의 반복 통계와 혼합하지 않는다.
                try (var executor = Executors.newFixedThreadPool(2)) {
                    var futures = executor.invokeAll(List.of(
                            (Callable<Void>) () -> { sequence(input, expected, 1, 2); return null; },
                            (Callable<Void>) () -> { sequence(input, expected, 1, 2); return null; }));
                    for (var future : futures) future.get();
                }
            }
            budget();
            Files.writeString(root.resolve("storage-evidence.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
                    "scope", "PRODUCT_STORAGE_OPERATIONS_NO_SERVER_NO_DB", "heapSampleMillis", 10,
                    "processCpuIncludesConcurrentOperations", true, "physicalDiskBytesMeasured", false,
                    "generatedBytesAtEnd", bytes(root), "rows", ROWS)));
        } finally { sampler.shutdownNow(); }
    }

    /** 실제 upload와 같은 파일 연산 순서를 쓰되 권한/DB 트랜잭션은 흉내 내지 않는다. */
    private static void sequence(Path input, String expected, int round, int concurrency) throws Exception {
        budget();
        long id = IDS.incrementAndGet();
        String label = input.getFileName().toString();
        Path staged;
        try (InputStream stream = Files.newInputStream(input)) {
            staged = timed(label, round, concurrency, "first_stage_force", () -> storage.stage(stream));
        }
        timed(label, round, concurrency, "first_validate", () -> storage.validate(staged));
        timed(label, round, concurrency, "first_atomic_install", () -> { storage.install(id, staged); return null; });
        Path duplicate;
        try (InputStream stream = Files.newInputStream(input)) {
            duplicate = timed(label, round, concurrency, "duplicate_stage_force", () -> storage.stage(stream));
        }
        timed(label, round, concurrency, "duplicate_validate", () -> storage.validate(duplicate));
        timed(label, round, concurrency, "duplicate_mismatch_install", () -> { storage.install(id, duplicate); return null; });
        // 제품 upload의 finally와 같은 자기 임시파일 정리이며 파일 처분 정책이 아니다.
        storage.discard(duplicate, null);
        var stored = timed(label, round, concurrency, "inspect_validate_only_not_complete", () -> storage.inspect(id).orElseThrow());
        Path original = outputsFile(id);
        String observed = timed(label, round, concurrency, "sha256_only_not_candidate", () -> hash(original));
        if (!expected.equals(observed) || stored.fileSize() != Files.size(input)) throw new AssertionError("원본 바이트가 다릅니다.");
        String downloadHash = timed(label, round, concurrency, "individual_resource_read_only_not_http", () -> {
            try (InputStream stream = storage.confirmedResource(stored.storagePath()).getInputStream()) { return hash(stream); }
        });
        if (!expected.equals(downloadHash)) throw new AssertionError("개별 읽기 바이트가 다릅니다.");
        Path zip = root.resolve("download-" + id + ".zip");
        timed(label, round, concurrency, "zip_write_only_not_http", () -> {
            try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(zip)); InputStream stream = Files.newInputStream(original)) {
                output.putNextEntry(new ZipEntry("frame-1." + stored.fileFormat().toLowerCase(java.util.Locale.ROOT)));
                stream.transferTo(output); output.closeEntry();
            }
            return null;
        });
        try (ZipInputStream stream = new ZipInputStream(Files.newInputStream(zip))) {
            if (stream.getNextEntry() == null || !expected.equals(hash(stream)) || stream.getNextEntry() != null)
                throw new AssertionError("ZIP 바이트가 다릅니다.");
        }
        budget();
    }

    private static <T> T timed(String label, int round, int concurrency, String operation, Callable<T> action) throws Exception {
        long begin = System.nanoTime(), cpu = OS.getProcessCpuTime(), before = heap();
        PEAK_HEAP.set(before);
        T result = action.call();
        Map<String, Object> row = Map.of("input", label, "round", round, "concurrency", concurrency,
                "operation", operation, "elapsedMs", (System.nanoTime() - begin) / 1e6,
                "processCpuMs", (OS.getProcessCpuTime() - cpu) / 1e6, "heapBefore", before,
                "heapAfter", heap(), "sampledProcessHeapPeak", PEAK_HEAP.get());
        synchronized (ROWS) { ROWS.add(row); }
        return result;
    }

    private static Path outputsFile(long id) { return root.resolve("outputs/attempt-results/" + id + "/result"); }
    private static long heap() { return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(); }
    private static String hash(Path file) throws Exception { try (InputStream input = Files.newInputStream(file)) { return hash(input); } }
    private static String hash(InputStream input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[65536];
        for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        return HexFormat.of().formatHex(digest.digest());
    }
    private static long bytes(Path path) throws Exception {
        try (var files = Files.walk(path)) {
            long total = 0;
            for (Path file : files.filter(value -> Files.isRegularFile(value, LinkOption.NOFOLLOW_LINKS)).toList()) total += Files.size(file);
            return total;
        }
    }
    private static void budget() throws Exception {
        if (System.nanoTime() > deadline || bytes(root) > LIMIT - 100L * 1024 * 1024)
            throw new IllegalStateException("전용 측정의 시간 또는 파일 예산을 초과했습니다.");
    }
}
