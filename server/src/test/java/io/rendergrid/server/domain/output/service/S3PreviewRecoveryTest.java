package io.rendergrid.server.domain.output.service;

import com.sun.nio.file.ExtendedOpenOption;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.config.S3PreviewProperties;
import io.rendergrid.server.common.exception.BusinessException;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;
import static org.junit.jupiter.api.Assertions.*;

class S3PreviewRecoveryTest {
    @TempDir Path root;

    private static RenderGridProperties settings(Path root) {
        return new RenderGridProperties(root, root, root, "blender");
    }

    private static S3PreviewProperties limits(long capacity, long budget) {
        return new S3PreviewProperties(DataSize.ofBytes(3), 2, DataSize.ofBytes(budget),
                DataSize.ofBytes(capacity), DataSize.ofBytes(3), Duration.ofSeconds(2));
    }

    private Path folder() throws IOException {
        return Files.createDirectories(root.resolve("attempt-results/1/previews/v1/s3"));
    }

    @Test void shrinkingReplacementDoesNotLendUnpublishedSavings() throws IOException {
        Path target = Files.write(folder().resolve("a.png"), new byte[8]);
        Path other = Files.write(folder().resolve("b.png"), new byte[2]);
        Path next = folder().resolve("c.png");
        var cache = new S3PreviewCache(settings(root), limits(6, 12));
        cache.initialize();
        try (var reader = cache.open(other)) {
            cache.reserve(target, 3);
            assertThrows(BusinessException.class, () -> cache.reserve(next, 1));
            cache.finish(target, 3, false);
            assertEquals(8, Files.size(target));
            cache.reserve(target, 3);
            Files.write(target, new byte[3]);
            cache.finish(target, 3, true);
            try (var published = cache.open(target)) {
                cache.reserve(next, 1);
                cache.finish(next, 1, false);
                assertEquals(2, reader.readAllBytes().length);
            }
        }
    }

    @Test void validatesTheSameHandleThatIsSent() throws IOException {
        Path png = folder().resolve("a.png");
        ImageIO.write(new BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB), "png", png.toFile());
        byte[] original = Files.readAllBytes(png);
        var cache = new S3PreviewCache(settings(root), new S3PreviewProperties(DataSize.ofBytes(3), 1,
                DataSize.ofKilobytes(4), DataSize.ofKilobytes(2), DataSize.ofKilobytes(1), Duration.ofSeconds(2)));
        cache.initialize();
        try (var reader = cache.open(png)) {
            Files.move(png, png.resolveSibling("old"), StandardCopyOption.ATOMIC_MOVE);
            Files.write(png, new byte[1]);
            assertTrue(reader.valid());
            assertArrayEquals(original, reader.readAllBytes());
        }
        try (var reader = cache.open(png)) { assertFalse(reader.valid()); }
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void actualWindowsDeleteDenialDoesNotBlockReaderOrRefundTwice() throws Exception {
        Path healthy = Files.write(folder().resolve("healthy.png"), new byte[2]);
        var retry = new CountDownLatch(1);
        var continueRetry = new CountDownLatch(1);
        var cache = new S3PreviewCache(settings(root), limits(6, 6)) {
            int calls;
            @Override void cleanup(Path directory) throws IOException {
                if (++calls == 2) {
                    retry.countDown();
                    try { assertTrue(continueRetry.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
                }
                super.cleanup(directory);
            }
        };
        cache.initialize();
        var work = cache.start(3);
        Path locked = Files.write(work.directory.resolve("source.exr"), new byte[3]);
        try (var handle = FileChannel.open(locked, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            IOException denied = assertThrows(IOException.class, work::close);
            assertTrue(Files.exists(locked));
            var attempt = executor.submit(() -> assertThrows(BusinessException.class, () -> cache.start(3)));
            try {
                assertTrue(retry.await(3, TimeUnit.SECONDS));
                var read = executor.submit(() -> {
                    try (var reader = cache.open(healthy)) { return reader.readAllBytes().length; }
                });
                assertEquals(2, read.get(2, TimeUnit.SECONDS));
                assertThrows(BusinessException.class, () -> cache.start(3));
            } finally { continueRetry.countDown(); }
            attempt.get(4, TimeUnit.SECONDS);
            System.out.println("Windows 삭제 거부 및 동시 읽기 확인 " + denied.getClass().getSimpleName());
        }
        work.close();
        try (var next = cache.start(3)) {
            assertFalse(Files.exists(locked));
            assertThrows(BusinessException.class, () -> cache.start(3));
        }
        try (var again = cache.start(3)) { assertTrue(Files.isDirectory(again.directory)); }
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void lockedCacheFileRemainsChargedUntilEvicted() throws IOException {
        Path victim = Files.write(folder().resolve("v.png"), new byte[3]);
        Path pinned = Files.write(folder().resolve("p.png"), new byte[3]);
        Path target = folder().resolve("new.png");
        var cache = new S3PreviewCache(settings(root), limits(6, 6));
        cache.initialize();
        try (var reader = cache.open(pinned)) {
            try (var lock = FileChannel.open(victim, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE)) {
                assertThrows(BusinessException.class, () -> cache.reserve(target, 3));
                assertTrue(Files.exists(victim));
                assertThrows(IOException.class, () -> cache.delete(victim));
                assertThrows(BusinessException.class, () -> cache.reserve(target, 1));
            }
            cache.reserve(target, 3);
            assertFalse(Files.exists(victim));
            Files.write(target, new byte[3]);
            cache.finish(target, 3, true);
            try (var second = cache.open(target)) {
                assertThrows(BusinessException.class, () -> cache.reserve(victim, 1));
            }
        }
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void unreadableOwnerStillChargesBytesAndPreservesLiveChild() throws IOException {
        Path directory = Files.createDirectories(root.resolve("s3-preview-staging/work-locked/preview-1"));
        Path marker = directory.resolve("blender.pids");
        ProcessHandle current = ProcessHandle.current();
        Files.writeString(marker, "v2\n123 unknown\n" + current.pid() + " " + current.info().startInstant().orElseThrow() + "\n");
        var cache = new S3PreviewCache(settings(root), limits(6, Files.size(marker) + 6));
        cache.initialize();
        try (var lock = FileChannel.open(marker, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ)) {
            assertThrows(IOException.class, () -> Files.readAllBytes(marker));
            try (var work = cache.start(3)) {
                assertThrows(BusinessException.class, () -> cache.start(3));
            }
        }
        assertEquals(PreviewOwner.State.LIVE, PreviewOwner.inspect(directory.getParent()));
        assertTrue(Files.exists(marker));
    }

    @Test void acquisitionIsInterruptedAndSlotRecovered() throws Exception {
        var cache = new S3PreviewCache(settings(root), limits(6, 6));
        cache.initialize();
        var cancelled = new CountDownLatch(1);
        try (var work = cache.start(3)) {
            assertThrows(BusinessException.class, () -> new S3PreviewDownload(Duration.ofMillis(400)).run(() -> {
                try { Thread.sleep(10000); }
                catch (InterruptedException e) { cancelled.countDown(); throw new IOException(e); }
                throw new IOException("획득 취소 신호 없음");
            }, work.directory.resolve("in"), 3, work));
        }
        assertTrue(cancelled.await(2, TimeUnit.SECONDS));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (true) {
            try (var next = cache.start(3)) { break; }
            catch (BusinessException busy) {
                if (System.nanoTime() > end) throw busy;
                Thread.sleep(10);
            }
        }
    }

    @Test void separateJvmsPreserveInterruptedAndUnknownOwners() throws Exception {
        Path staging = Files.createDirectories(root.resolve("s3-preview-staging"));
        var live = Files.createDirectories(staging.resolve("work-live/preview-1"));
        PreviewOwner.write(live, Set.of(ProcessHandle.current()));
        runJvm("seed");
        runJvm("recover");
        assertTrue(Files.exists(live.resolve("blender.pids")));
    }

    private void runJvm(String mode) throws Exception {
        List<String> entries = new ArrayList<>();
        if (getClass().getClassLoader() instanceof URLClassLoader loader) {
            for (var url : loader.getURLs()) entries.add(Path.of(url.toURI()).toString());
        }
        String cp = entries.isEmpty() ? System.getProperty("java.class.path") : String.join(File.pathSeparator, entries);
        Path arguments = Files.writeString(root.resolve("classpath.args"), "-cp \"" + cp.replace('\\', '/') + "\"");
        Path log = root.resolve(mode + ".log");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "@" + arguments, getClass().getName(), mode, root.toString(), Long.toString(ProcessHandle.current().pid())).directory(root.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); } catch (IOException e) { throw new AssertionError(e); }
            });
            System.out.print(Files.readString(log));
        } finally {
            if (process.isAlive()) assertTrue(process.destroyForcibly().waitFor(5, TimeUnit.SECONDS));
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[1]);
        Path staging = root.resolve("s3-preview-staging");
        var cache = new S3PreviewCache(settings(root), limits(6, 4096));
        cache.initialize();
        if ("seed".equals(args[0])) {
            int i = 0;
            for (String value : List.of("starting", "", "broken", "123", "v2\nstarting\n",
                    "v2\n" + args[2] + " 1970-01-01T00:00:00Z\n")) {
                var work = Files.createDirectories(staging.resolve("work-old-" + i++ + "/preview-1"));
                Files.writeString(work.resolve("blender.pids"), value);
            }
            // 자원 반환 전에 JVM을 종료한 상황을 재현한다.
            var interrupted = cache.start(3);
            PreviewOwner.write(Files.createDirectory(interrupted.directory.resolve("preview-1")), Set.of());
            Files.write(interrupted.directory.resolve("source.exr"), new byte[512]);
        } else {
            assertEquals(PreviewOwner.State.LIVE, PreviewOwner.inspect(staging.resolve("work-live")));
            for (int i = 0; i < 6; i++) {
                assertEquals(PreviewOwner.State.UNKNOWN, PreviewOwner.inspect(staging.resolve("work-old-" + i)));
            }
            var small = new S3PreviewCache(settings(root), limits(6, 512));
            small.initialize();
            assertThrows(BusinessException.class, () -> small.start(3));
            try (var work = cache.start(3)) { assertTrue(Files.isDirectory(work.directory)); }
            try (var paths = Files.list(staging)) { assertEquals(8, paths.count()); }
        }
        System.out.println(args[0] + " JVM " + ProcessHandle.current().pid());
    }
}
