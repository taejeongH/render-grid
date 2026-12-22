package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.config.S3PreviewProperties;
import io.rendergrid.server.common.exception.BusinessException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import io.rendergrid.server.domain.output.controller.OutputQueryController;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.mock.web.MockHttpServletResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;
import software.amazon.awssdk.core.ResponseInputStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class S3PreviewTest {
    @TempDir Path directory;

    private S3PreviewCache cache() throws IOException {
        var limits = new S3PreviewProperties(DataSize.ofGigabytes(1), 1, DataSize.ofGigabytes(2),
                DataSize.ofBytes(6), DataSize.ofBytes(3), Duration.ofSeconds(120));
        var cache = new S3PreviewCache(new RenderGridProperties(directory, directory, directory, "blender"), limits);
        cache.initialize();
        return cache;
    }

    private void download(ResponseInputStream<?> input, Path target, long size, Duration timeout) throws IOException {
        try (var work = cache().start(size)) {
            new S3PreviewDownload(timeout).run(() -> input, target, size, work);
        }
    }

    @Test void exactAndShortAndOverlongBodies() throws Exception {
        for (int size : new int[]{2, 3, 4}) {
            Path target = directory.resolve("source-" + size);
            try (var input = spy(new ResponseInputStream<>("v1", new ByteArrayInputStream(new byte[size])))) {
                if (size == 3) {
                    download(input, target, 3, Duration.ofSeconds(2));
                    assertEquals(3, Files.size(target));
                    verify(input, never()).abort();
                } else {
                    assertThrows(BusinessException.class, () ->
                            download(input, target, 3, Duration.ofSeconds(2)));
                    verify(input).abort();
                    assertTrue(Files.size(target) <= 3);
                }
            }
        }
    }

    @Test void blockedDownloadIsAborted() throws Exception {
        var input = mock(ResponseInputStream.class);
        var aborted = new CountDownLatch(1);
        doAnswer(call -> { aborted.countDown(); return null; }).when(input).abort();
        when(input.read(any(byte[].class), anyInt(), anyInt())).thenAnswer(call -> {
            assertTrue(aborted.await(3, TimeUnit.SECONDS));
            return -1;
        });
        assertThrows(BusinessException.class, () ->
                download(input, directory.resolve("timeout"), 3, Duration.ofMillis(300)));
        verify(input, timeout(2000)).abort();
    }

    @Test void oldestIdleFileIsRemovedAndUnidentifiedWorkPreserved() throws Exception {
        Path folder = Files.createDirectories(directory.resolve("attempt-results/1/previews/v1/s3"));
        Path a = Files.write(folder.resolve("a.png"), new byte[3]);
        Path b = Files.write(folder.resolve("b.png"), new byte[3]);
        Path stale = Files.createDirectories(directory.resolve("s3-preview-staging/work-old"));
        Files.write(stale.resolve("source.exr"), new byte[4]);
        var cache = cache();
        try (var work = cache.start(3)) { assertTrue(Files.exists(stale)); }
        cache.open(b).close();
        cache.open(a).close();
        cache.reserve(folder.resolve("c.png"), 3);
        assertFalse(Files.exists(b));
        assertTrue(Files.exists(a));
    }

    @Test void restartAndReaderAndPublishReservations() throws Exception {
        Path folder = Files.createDirectories(directory.resolve("attempt-results/1/previews/v1/s3"));
        Path a = Files.write(folder.resolve("a.png"), new byte[3]);
        Path b = Files.write(folder.resolve("b.png"), new byte[3]);
        Path c = folder.resolve("c.png");
        var cache = cache();
        try (var reader = cache.open(a)) {
            assertThrows(IOException.class, () -> cache.delete(a));
            cache.reserve(c, 3);
            assertFalse(Files.exists(b));
            assertThrows(BusinessException.class, () -> cache.reserve(b, 3));
            Files.write(c, new byte[3]);
            cache.finish(c, 3, true);
            assertEquals(3, reader.readAllBytes().length);
        }
        cache.delete(a);
        try (var hit = cache().open(c)) { assertEquals(3, hit.readAllBytes().length); }
    }

    @Test void concurrentWorkRejectedAndSlotRecovered() throws Exception {
        var cache = cache();
        try (var work = cache.start(3)) {
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                executor.submit(() -> assertThrows(BusinessException.class, () -> cache.start(3))).get(3, TimeUnit.SECONDS);
            }
        }
        try (var work = cache.start(3)) { assertTrue(Files.isDirectory(work.directory)); }
    }

    @Test void realReadersCloseOnSuccessNoConsumptionAndDisconnect() throws Exception {
        Path folder = Files.createDirectories(directory.resolve("attempt-results/1/previews/v1/s3"));
        Path file = Files.write(folder.resolve("a.png"), new byte[3]);
        var cache = cache();
        var queries = mock(OutputQueryService.class);
        var previews = mock(OutputPreviewCacheService.class);
        var output = new ConfirmedOutput(1, 1, "EXR", 3, Instant.EPOCH, null, null,
                ResultStorageBackend.S3, "bucket", "key", "version", "target");
        when(queries.get(1, 1)).thenReturn(output);
        when(previews.open(1, output)).thenAnswer(call -> cache.open(file));
        var controller = new OutputQueryController(queries, mock(OutputReadService.class), previews);
        var normal = new MockHttpServletResponse();
        controller.preview(1, 1, normal);
        assertEquals(3, normal.getContentAsByteArray().length);
        var unused = cache.open(file);
        unused.close();
        unused.close();
        var failed = mock(HttpServletResponse.class);
        var stream = mock(ServletOutputStream.class);
        when(failed.getOutputStream()).thenReturn(stream);
        doThrow(new IOException("연결 중단")).when(stream).write(any(byte[].class), anyInt(), anyInt());
        assertThrows(IOException.class, () -> controller.preview(1, 1, failed));
        cache.delete(file);
        assertFalse(Files.exists(file));
    }

    @Test void replacementReservesOnlyGrowthAndRollsBack() throws Exception {
        Path folder = Files.createDirectories(directory.resolve("attempt-results/1/previews/v1/s3"));
        Path target = Files.write(folder.resolve("a.png"), new byte[3]);
        Path other = Files.write(folder.resolve("b.png"), new byte[3]);
        var cache = cache();
        try (var reader = cache.open(other)) {
            cache.reserve(target, 3);
            assertThrows(BusinessException.class, () -> cache.open(target));
            cache.finish(target, 3, false);
            assertTrue(Files.exists(target));
            cache.reserve(target, 3);
            cache.finish(target, 3, true);
        }
        assertTrue(Files.exists(other));
    }

    @Test void unknownResidualDoesNotBlockHitsAndRetriesAfterRelease() throws Exception {
        Path folder = Files.createDirectories(directory.resolve("attempt-results/1/previews/v1/s3"));
        Path target = Files.write(folder.resolve("a.png"), new byte[3]);
        Path leftover = Files.createDirectories(directory.resolve("s3-preview-staging/work-old/preview-old"));
        Path marker = Files.writeString(leftover.resolve("blender.pids"), "starting");
        var cache = cache();
        try (var work = cache.start(1)) { assertTrue(Files.exists(marker)); }
        try (var reader = cache.open(target)) { assertEquals(3, reader.readAllBytes().length); }
        try (var work = cache.start(1)) { assertTrue(Files.exists(leftover)); }
    }

    @Test void lateGetAndDelayedAbortKeepSlotUntilExit() throws Exception {
        var cache = cache();
        var acquired = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var aborting = new CountDownLatch(1);
        var abortRelease = new CountDownLatch(1);
        var input = mock(ResponseInputStream.class);
        doAnswer(call -> {
            aborting.countDown();
            assertTrue(abortRelease.await(5, TimeUnit.SECONDS));
            throw new IllegalStateException("중단 실패");
        }).when(input).abort();
        try (var work = cache.start(1)) {
            assertThrows(BusinessException.class, () -> new S3PreviewDownload(Duration.ofMillis(300)).run(() -> {
                acquired.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException interruption) {
                    // 인터럽트를 받고도 늦게 반환하는 SDK 모사
                    try { release.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException again) { throw new IOException(again); }
                }
                return input;
            }, work.directory.resolve("in"), 1, work));
        }
        assertEquals(0, acquired.getCount());
        assertThrows(BusinessException.class, () -> cache.start(1));
        release.countDown();
        assertTrue(aborting.await(3, TimeUnit.SECONDS));
        assertThrows(BusinessException.class, () -> cache.start(1));
        abortRelease.countDown();
        verify(input, timeout(3000)).close();
        awaitSlot(cache);
    }

    private void awaitSlot(S3PreviewCache cache) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (true) {
            try (var work = cache.start(1)) { return; }
            catch (BusinessException busy) {
                if (System.nanoTime() >= end) throw busy;
                Thread.sleep(10);
            }
        }
    }

    @Test void failedAbortAndCloseRecoverOnceOrKeepReservation() throws Exception {
        for (boolean recover : new boolean[]{true, false}) {
            var limits = new S3PreviewProperties(DataSize.ofBytes(3), 1, DataSize.ofBytes(6),
                    DataSize.ofBytes(6), DataSize.ofBytes(3), Duration.ofSeconds(1));
            var cache = spy(new S3PreviewCache(new RenderGridProperties(directory, directory, directory, "blender"), limits));
            cache.initialize();
            var work = cache.start(3);
            var input = mock(ResponseInputStream.class);
            when(input.read(any(byte[].class), anyInt(), anyInt())).thenReturn(-1);
            doThrow(new IllegalStateException("중단 실패")).when(input).abort();
            var close = doThrow(new IOException("종료 실패"));
            var allowClose = new CountDownLatch(1);
            if (recover) close.doAnswer(call -> {
                assertTrue(allowClose.await(5, TimeUnit.SECONDS));
                return null;
            });
            close.when(input).close();
            Path source = work.directory.resolve("source");
            assertThrows(BusinessException.class, () ->
                    new S3PreviewDownload(Duration.ofSeconds(2)).run(() -> input, source, 3, work));
            work.close();
            work.close();
            assertThrows(BusinessException.class, () -> cache.start(3));
            assertTrue(Files.exists(source));
            if (recover) {
                allowClose.countDown();
                awaitSlot(cache);
                try (var next = cache.start(3)) {
                    assertThrows(BusinessException.class, () -> cache.start(1));
                }
                verify(cache).cleanup(work.directory);
                verify(input, times(2)).close();
                assertFalse(Files.exists(source));
            } else {
                verify(input, timeout(3000).times(4)).close();
                assertThrows(BusinessException.class, () -> cache.start(3));
                verify(cache, never()).cleanup(work.directory);
                assertTrue(Files.exists(source));
            }
        }
    }

    @Test void failedCleanupRetainsBytesAndRetriesExactlyOnce() throws Exception {
        var limits = new S3PreviewProperties(DataSize.ofBytes(3), 2, DataSize.ofBytes(6),
                DataSize.ofBytes(6), DataSize.ofBytes(3), Duration.ofSeconds(1));
        var cache = spy(new S3PreviewCache(new RenderGridProperties(directory, directory, directory, "blender"), limits));
        cache.initialize();
        var work = cache.start(3);
        doThrow(new IOException("삭제 실패")).doThrow(new IOException("재시도 실패"))
                .doCallRealMethod().when(cache).cleanup(work.directory);
        assertThrows(IOException.class, work::close);
        work.close();
        assertThrows(BusinessException.class, () -> cache.start(3));
        try (var next = cache.start(3)) {
            assertFalse(Files.exists(work.directory));
            assertThrows(BusinessException.class, () -> cache.start(3));
        }
        verify(cache, times(3)).cleanup(work.directory);
    }

    @Test void lateEofAndSlowAbortDoNotPublishOrReleaseSlotEarly() throws Exception {
        var cache = cache();
        var abortStarted = new CountDownLatch(1);
        var finishAbort = new CountDownLatch(1);
        var input = mock(ResponseInputStream.class);
        when(input.read(any(byte[].class), anyInt(), anyInt())).thenReturn(1).thenAnswer(call -> {
            assertTrue(abortStarted.await(5, TimeUnit.SECONDS));
            return -1;
        });
        doAnswer(call -> {
            abortStarted.countDown();
            assertTrue(finishAbort.await(5, TimeUnit.SECONDS));
            return null;
        }).when(input).abort();
        var work = cache.start(1);
        try (work) {
            assertThrows(BusinessException.class, () -> new S3PreviewDownload(Duration.ofMillis(300)).run(
                    () -> input, work.directory.resolve("source.exr"), 1, work));
        }
        try {
            assertTrue(abortStarted.await(3, TimeUnit.SECONDS));
            assertThrows(BusinessException.class, () -> cache.start(1));
            assertTrue(Files.isDirectory(work.directory));
        } finally { finishAbort.countDown(); }
        awaitSlot(cache);
        assertFalse(Files.exists(work.directory));
        verify(input, times(1)).abort();
        verify(input, never()).close();
    }

    @Test void liveBlenderMarkerHoldsSlotAndFiles() throws Exception {
        var cache = cache();
        var work = cache.start(3);
        Path preview = Files.createDirectory(work.directory.resolve("preview-1"));
        PreviewOwner.write(preview, Set.of(ProcessHandle.current()));
        work.close();
        assertThrows(BusinessException.class, () -> cache.start(1));
        Path owner = preview.resolve("blender.pids");
        assertTrue(Files.exists(owner));
        Files.writeString(owner, "starting");
        try (var next = cache.start(3)) { assertTrue(Files.exists(owner)); }
    }

    @Test void partialScanServesKnownFilesButBlocksNewWork() throws Exception {
        Path folder = Files.createDirectories(directory.resolve("attempt-results/1/previews/v1/s3"));
        Path healthy = Files.write(folder.resolve("healthy.png"), new byte[3]);
        Path problem = Files.write(folder.resolve("problem.png"), new byte[3]);
        var limits = new S3PreviewProperties(DataSize.ofBytes(3), 1, DataSize.ofBytes(6),
                DataSize.ofBytes(6), DataSize.ofBytes(3), Duration.ofSeconds(1));
        var cache = spy(new S3PreviewCache(new RenderGridProperties(directory, directory, directory, "blender"), limits));
        doThrow(new IOException("파일 크기 확인 불가")).when(cache).check(problem);
        cache.initialize();
        try (var hit = cache.open(healthy)) { assertEquals(3, hit.readAllBytes().length); }
        assertThrows(BusinessException.class, () -> cache.start(3));
        doCallRealMethod().when(cache).check(problem);
        try (var next = cache.start(3)) { assertTrue(Files.isDirectory(next.directory)); }
    }

    @Test @Tag("blender")
    void stagedMultilayerExrWithRealBlender() throws Exception {
        Path script = directory.resolve("fixture.py");
        try (var input = getClass().getResourceAsStream("/output/create_fixture.py")) { Files.copy(input, script); }
        String executable = System.getenv("BLENDER_EXECUTABLE");
        Process process = new ProcessBuilder(executable, "--background", "--factory-startup", "--disable-autoexec",
                "--python-exit-code", "20", "--python", script.toString(), "--", directory.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally { if (process.isAlive()) process.destroyForcibly().waitFor(); }
        byte[] original = Files.readAllBytes(directory.resolve("OPEN_EXR_MULTILAYER-ZIP.exr"));
        var properties = new RenderGridProperties(directory, directory, directory, executable);
        try (var work = cache().start(original.length);
                var input = new ResponseInputStream<>("v1", new ByteArrayInputStream(original))) {
            Path source = work.directory.resolve("source.exr");
            new S3PreviewDownload(Duration.ofSeconds(10)).run(() -> input, source, original.length, work);
            try (var png = new OutputPreviewService(properties).create(source, work.directory)) {
                assertEquals("PNG", new OutputValidator().validate(png.file()));
                assertArrayEquals(original, Files.readAllBytes(source));
            }
        }
    }
}
