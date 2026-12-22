package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.config.S3PreviewProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import java.io.FilterInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.NoSuchFileException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import io.rendergrid.validation.OutputFileValidator;
import io.rendergrid.validation.InvalidOutputFormatException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.CompletableFuture;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class S3PreviewCache {
    private final Path root;
    private final Path staging;
    private final S3PreviewProperties limits;
    private final Map<Path, Long> sizes = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<Path, Integer> readers = new LinkedHashMap<>();
    private final Set<Path> busy = new HashSet<>();
    private long used;
    private long reserved;
    private long working;
    private int active;
    private boolean initialized;

    public S3PreviewCache(RenderGridProperties properties, S3PreviewProperties limits) {
        root = properties.outputsDirectory().toAbsolutePath().normalize();
        staging = root.resolve("s3-preview-staging");
        this.limits = limits;
    }

    private final ReentrantLock recovery = new ReentrantLock();
    private final Set<Path> isolated = new HashSet<>();
    private long isolatedBytes;
    private int isolatedLive;
    private final Map<Path, PreviewOwner.State> reported = new LinkedHashMap<>();
    private final Map<Path, Long> leftovers = new LinkedHashMap<>();
    private final Map<Path, Long> reservations = new LinkedHashMap<>();
    private boolean unknown;
    private final Map<Path, Work> waiting = new LinkedHashMap<>();

    private static void warn(Path file, Throwable failure) {
        System.getLogger(S3PreviewCache.class.getName()).log(System.Logger.Level.WARNING,
                "미리보기 파일 회수 또는 조회 실패 " + file, failure);
    }

    // 일부 파일을 확인하지 못해도 다른 정상 캐시의 조회는 허용한다.
    synchronized void initialize() {
        if (initialized) return;
        try {
            check(staging);
            Files.createDirectories(staging);
            try (var files = Files.newDirectoryStream(staging, "work-*")) {
                for (Path file : files) isolated.add(file);
            }
            initialized = true;
        } catch (IOException | DirectoryIteratorException failure) { warn(staging, failure); }
        scan();
    }

    private void scan() {
        if (!busy.isEmpty()) { unknown = true; return; }
        unknown = false;
        Path attempts = root.resolve("attempt-results");
        var modified = new LinkedHashMap<Path, Long>();
        var lengths = new LinkedHashMap<Path, Long>();
        try {
            check(attempts);
            if (!Files.notExists(attempts)) {
                try (var dirs = Files.newDirectoryStream(attempts)) {
                    for (Path attempt : dirs) {
                        if (!attempt.getFileName().toString().matches("[0-9]+")) continue;
                        Path directory = attempt.resolve("previews/v1/s3");
                        try {
                            check(directory);
                            if (Files.notExists(directory)) continue;
                            try (var files = Files.newDirectoryStream(directory, "*.png")) {
                                for (Path file : files) {
                                    try {
                                        check(file);
                                        long length = Files.size(file);
                                        modified.put(file, Files.getLastModifiedTime(file).toMillis());
                                        lengths.put(file, length);
                                    } catch (NoSuchFileException removed) {
                                        // 삭제 작업자가 이미 정리했다.
                                    } catch (IOException failure) { unknown = true; warn(file, failure); }
                                }
                            }
                        } catch (NoSuchFileException removed) {
                            // 탐색 도중 삭제된 Attempt는 제외한다.
                        } catch (IOException | DirectoryIteratorException failure) { unknown = true; warn(directory, failure); }
                    }
                }
            }
        } catch (IOException | DirectoryIteratorException failure) { unknown = true; warn(attempts, failure); }
        sizes.clear();
        used = 0;
        lengths.keySet().stream().sorted(Comparator.comparingLong(modified::get))
                .forEach(file -> record(file, lengths.get(file)));
    }

    void cleanup(Path directory) throws IOException {
        if (!Files.notExists(directory)) new OutputPreviewService.Preview(directory).close();
    }

    // 재시작 전 작업은 현재 JVM의 소유가 아니다. PID가 사라져도 자식의 종료까지 증명할 수 없다.
    private void measureIsolated(List<Work> transferred) throws IOException {
        int live = 0;
        long bytes = 0;
        for (Path directory : List.copyOf(isolated)) {
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                isolated.remove(directory);
                reported.remove(directory);
                continue;
            }
            PreviewOwner.State state;
            try {
                state = PreviewOwner.inspect(directory);
            } catch (IOException | UncheckedIOException failure) {
                // 소유권 확인과 용량 측정을 구분한다. 크기도 확인할 수 없으면 아래 재측정에서 중단한다.
                state = PreviewOwner.State.UNKNOWN;
                if (reported.get(directory) != state) warn(directory, failure);
            }
            if (state == PreviewOwner.State.LIVE) live++;
            if (reported.put(directory, state) != state) {
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                        "이전 작업 원위치 격리 작업={0}, 소유자 상태={1}", directory.getFileName(), state);
            }
            try (var paths = Files.walk(directory)) {
                var iterator = paths.iterator();
                while (iterator.hasNext()) {
                    var attributes = Files.readAttributes(iterator.next(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attributes.isDirectory()) bytes = Math.addExact(bytes, attributes.size());
                }
            }
        }
        synchronized (this) {
            // 격리 용량을 확정한 뒤에만 기존 예약을 한 번 반환한다.
            for (Work work : transferred) {
                if (waiting.remove(work.directory, work)) {
                    working -= work.bytes;
                    active--;
                }
            }
            isolatedBytes = bytes;
            isolatedLive = live;
        }
    }

    // 정리 재시도는 한 번에 한 요청만 수행한다. 디스크 접근 중에는 reader와 게시를 막지 않는다.
    private void recover() throws IOException {
        if (!recovery.tryLock()) throw unavailable();
        try {
            List<Work> retry;
            Map<Path, Long> failed;
            synchronized (this) {
                if (!initialized) throw unavailable();
                if (unknown) scan();
                if (unknown) throw unavailable();
                retry = List.copyOf(waiting.values());
                failed = Map.copyOf(leftovers);
            }
            for (Work work : retry) isolated.add(work.directory);
            for (var entry : failed.entrySet()) {
                Path file = entry.getKey();
                try {
                    if (PreviewOwner.inspect(file) != PreviewOwner.State.NONE) continue;
                    cleanup(file);
                    synchronized (this) {
                        if (leftovers.remove(file, entry.getValue())) working -= entry.getValue();
                    }
                } catch (IOException | UncheckedIOException failure) { warn(file, failure); }
            }
            measureIsolated(retry);
        } finally { recovery.unlock(); }
    }

    void check(Path path) throws IOException {
        if (!path.startsWith(root)) throw new IOException("미리보기 경로가 저장소를 벗어났습니다.");
        for (Path p = path; !p.equals(root); p = p.getParent()) {
            if (Files.isSymbolicLink(p)) throw new IOException("미리보기 경로에 링크를 사용할 수 없습니다.");
        }
    }

    private void record(Path path, long size) {
        Long previous = sizes.put(path, size);
        used += size - (previous == null ? 0 : previous);
    }

    private void forget(Path path) {
        Long size = sizes.remove(path);
        if (size != null) used -= size;
    }

    static BusinessException unavailable() {
        return new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE);
    }

    Work start(long sourceSize) throws IOException { return start(sourceSize, null); }

    Work start(long sourceSize, Path target) throws IOException {
        recover();
        long bytes = Math.addExact(sourceSize, limits.maxPngSize().toBytes());
        synchronized (this) {
            if (active + isolatedLive >= limits.maxConcurrentGenerations() || bytes > limits.maxWorkingSize().toBytes() - working - isolatedBytes)
                throw unavailable();
            working += bytes;
            active++;
        }
        try {
            var store = Files.getFileStore(staging);
            Set<Path> attempted = new HashSet<>();
            if (target != null) attempted.add(target);
            while (store.getUsableSpace() < bytes) evict(attempted);
            return new Work(Files.createTempDirectory(staging, "work-"), bytes);
        } catch (IOException | RuntimeException | Error failure) {
            synchronized (this) { working -= bytes; active--; }
            throw failure;
        }
    }

    final class Work implements AutoCloseable {
        final Path directory;
        private final long bytes;
        private CompletableFuture<Void> pending;
        private boolean closed;
        private Closeable quarantined;

        Work(Path directory, long bytes) {
            this.directory = directory;
            this.bytes = bytes;
        }

        void defer(CompletableFuture<Void> cleanup) { pending = cleanup; }
        void quarantine(Closeable stream) { quarantined = stream; }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            if (pending == null && quarantined == null) {
                release();
                return;
            }
            var ready = pending == null ? CompletableFuture.<Void>completedFuture(null) : pending;
            ready.whenComplete((ignored, error) -> Thread.ofVirtual().start(() -> {
                if (error != null) { warn(directory, error); return; }
                if (quarantined != null && !retryClose()) return;
                try { release(); }
                catch (IOException | UncheckedIOException failure) { warn(directory, failure); }
            }));
        }

        // GET과 중단 작업이 끝난 뒤 한 작업만 재시도한다. 지연된 close와 경합하지 않는다.
        private boolean retryClose() {
            var failure = new IOException("S3 본문 종료 미확인으로 슬롯과 예약 용량을 보존합니다.");
            warn(directory, new IOException("S3 본문 종료를 최대 3회 재시도합니다."));
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    Thread.sleep(100L * attempt);
                    quarantined.close();
                    System.getLogger(getClass().getName()).log(System.Logger.Level.INFO,
                            "S3 본문 종료 확인 작업={0}, 재시도={1}", directory.getFileName(), attempt);
                    return true;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    failure.addSuppressed(interrupted);
                    break;
                } catch (IOException | RuntimeException retryFailure) {
                    failure.addSuppressed(retryFailure);
                }
            }
            warn(directory, failure);
            return false;
        }

        private void release() throws IOException {
            try {
                if (PreviewOwner.inspect(directory) != PreviewOwner.State.NONE) {
                    synchronized (S3PreviewCache.this) { waiting.put(directory, this); }
                    return;
                }
            } catch (IOException | UncheckedIOException failure) {
                synchronized (S3PreviewCache.this) { waiting.put(directory, this); }
                throw failure;
            }
            try {
                cleanup(directory);
                synchronized (S3PreviewCache.this) { working -= bytes; }
            } catch (IOException | UncheckedIOException failure) {
                synchronized (S3PreviewCache.this) { leftovers.put(directory, bytes); }
                throw failure;
            } finally {
                synchronized (S3PreviewCache.this) { active--; }
            }
        }
    }

    synchronized Reader open(Path path) throws IOException {
        if (busy.contains(path)) throw unavailable();
        if (!unknown && !sizes.containsKey(path)) return null;
        check(path);
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            forget(path);
            return null;
        }
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            long actual = channel.size();
            record(path, actual);
            if (actual > limits.maxPngSize().toBytes()) {
                channel.close();
                return null;
            }
            Reader reader = new Reader(path, channel);
            readers.merge(path, 1, Integer::sum);
            return reader;
        } catch (IOException | RuntimeException | Error failure) {
            try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    final class Reader extends FilterInputStream {
        private final Path path;
        private final FileChannel channel;
        private boolean closed;

        private Reader(Path path, FileChannel channel) {
            super(Channels.newInputStream(channel));
            this.path = path;
            this.channel = channel;
        }

        boolean valid() throws IOException {
            try {
                boolean png = "PNG".equals(new OutputFileValidator().validateChannel(channel));
                channel.position(0);
                return png;
            } catch (InvalidOutputFormatException invalid) { return false; }
        }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            try { super.close(); }
            finally {
                synchronized (S3PreviewCache.this) {
                    readers.compute(path, (key, n) -> n == 1 ? null : n - 1);
                }
            }
        }
    }

    // 삭제 작업자는 DB에서 삭제된 결과만 정리한다. 열린 응답이 있으면 기존 정리 목록으로 재시도한다.
    public synchronized void delete(Path path) throws IOException {
        if (busy.contains(path) || readers.containsKey(path)) throw new IOException("미리보기를 사용 중입니다.");
        Files.deleteIfExists(path);
        forget(path);
    }

    private void evict(Set<Path> attempted) throws IOException {
        Path victim;
        synchronized (this) {
            victim = sizes.keySet().stream().filter(p -> !busy.contains(p) && !readers.containsKey(p)
                    && !attempted.contains(p)).findFirst().orElseThrow(S3PreviewCache::unavailable);
            busy.add(victim);
        }
        try {
            check(victim);
            Files.deleteIfExists(victim);
            synchronized (this) { forget(victim); }
        } catch (IOException failure) {
            attempted.add(victim);
            warn(victim, failure);
        } finally {
            synchronized (this) { busy.remove(victim); }
        }
    }

    void reserve(Path target, long bytes) throws IOException {
        long delta;
        synchronized (this) {
            if (unknown || readers.containsKey(target) || !busy.add(target)) throw unavailable();
            delta = bytes - sizes.getOrDefault(target, 0L);
        }
        try {
            Set<Path> attempted = new HashSet<>();
            while (true) {
                synchronized (this) {
                    if (delta <= limits.maxCacheSize().toBytes() - used - reserved) {
                        // 교체로 줄어들 용량은 게시 성공 시점에만 다른 요청에 돌려준다.
                        long increase = Math.max(0, delta);
                        reservations.put(target, increase);
                        reserved += increase;
                        return;
                    }
                }
                evict(attempted);
            }
        } catch (IOException | RuntimeException | Error failure) {
            synchronized (this) { busy.remove(target); }
            throw failure;
        }
    }

    synchronized void finish(Path target, long bytes, boolean installed) {
        Long delta = reservations.remove(target);
        if (delta == null) throw new IllegalStateException("미리보기 게시 예약이 없습니다.");
        if (installed) record(target, bytes);
        reserved -= delta;
        busy.remove(target);
    }
}
