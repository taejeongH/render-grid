package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.service.OutputPreviewCacheService;
import io.rendergrid.server.domain.output.service.OutputPreviewService;
import io.rendergrid.server.domain.output.service.S3PreviewService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutputPreviewCacheServiceTest {
    @Test void rejectsMissingVersionBeforeTransactionOrBlender() {
        var s3 = new ConfirmedOutput(11, 3, "EXR", 68, Instant.EPOCH, null, null,
                ResultStorageBackend.S3);
        assertEquals(OutputErrorCode.OUTPUT_STORAGE_UNAVAILABLE,
                assertThrows(BusinessException.class, () -> outputPreviewCacheService.open(10, s3)).getErrorCode());
        verifyNoInteractions(transactionManager, outputPreviewService);
    }
    @TempDir Path directory;
    final OutputPreviewService outputPreviewService = mock(OutputPreviewService.class);
    final JobRepository jobRepository = mock(JobRepository.class);
    final RenderOutputRepository renderOutputRepository = mock(RenderOutputRepository.class);
    final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    OutputStorage outputStorage;
    OutputPreviewCacheService outputPreviewCacheService;
    final ConfirmedOutput output = new ConfirmedOutput(11, 3, "EXR", 4, Instant.EPOCH, "attempt-results/7/result", "EJD_001");
    byte[] png;

    @BeforeEach void setup() throws Exception {
        png = OutputValidatorTest.png();
        outputStorage = new OutputStorage(new RenderGridProperties(directory, directory.resolve("outputs"), directory.resolve("analysis"), "blender"), new OutputValidator());
        Files.createDirectories(outputStorage.file(7).getParent());
        Files.write(outputStorage.file(7), new byte[]{1, 2, 3, 4});
        when(jobRepository.findByIdForUpdate(10)).thenReturn(Optional.of(mock(Job.class)));
        when(renderOutputRepository.findConfirmedByJobIdAndFrame(10, 3)).thenReturn(Optional.of(output));
        when(renderOutputRepository.findById(11L)).thenReturn(Optional.of(new RenderOutput(1L, 7L, output.storagePath(), "EXR", 4, Instant.EPOCH)));
        when(transactionManager.getTransaction(any())).thenAnswer(invocation -> mock(TransactionStatus.class));
        when(outputPreviewService.create(any())).thenAnswer(invocation -> generated(png));
        outputPreviewCacheService = service();
    }

    private OutputPreviewCacheService service() {
        return new OutputPreviewCacheService(outputPreviewService, outputStorage, jobRepository,
                renderOutputRepository, transactionManager, mock(S3PreviewService.class));
    }

    private OutputPreviewService.Preview generated(byte[] bytes) throws IOException {
        Path workspace = Files.createTempDirectory(directory, "conversion-");
        Files.write(workspace.resolve("preview.png"), bytes);
        return new OutputPreviewService.Preview(workspace);
    }

    private byte[] read(OutputPreviewCacheService service) throws IOException {
        try (var input = service.open(10, output)) { return input.readAllBytes(); }
    }

    @Test void repeatedAndRestartedRequestsReuseDiskAndPreserveOriginal() throws Exception {
        assertArrayEquals(png, read(outputPreviewCacheService));
        assertArrayEquals(png, read(outputPreviewCacheService));
        assertArrayEquals(png, read(service()));
        verify(outputPreviewService, times(1)).create(outputStorage.file(7));
        assertArrayEquals(new byte[]{1, 2, 3, 4}, Files.readAllBytes(outputStorage.file(7)));
        assertArrayEquals(png, Files.readAllBytes(outputStorage.previewFile(7, 11)));
        verifyNoMoreInteractions(outputPreviewService);
    }

    @Test void concurrentFirstRequestsGenerateOnceAndAllReceiveCompletePng() throws Exception {
        CountDownLatch converting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(outputPreviewService.create(any())).thenAnswer(invocation -> {
            converting.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return generated(png);
        });
        try (var executor = Executors.newFixedThreadPool(8)) {
            List<Future<byte[]>> results = new ArrayList<>();
            for (int index = 0; index < 8; index++) results.add(executor.submit(() -> read(outputPreviewCacheService)));
            try { assertTrue(converting.await(5, TimeUnit.SECONDS)); }
            finally { release.countDown(); }
            for (var result : results) assertArrayEquals(png, result.get(5, TimeUnit.SECONDS));
        }
        verify(outputPreviewService, times(1)).create(any());
    }

    @Test void missingCorruptAndOldPolicyCachesAreRegenerated() throws Exception {
        Path oldPolicy = outputStorage.previewFile(7, 11).getParent().getParent().resolve("v0/11.png");
        Files.createDirectories(oldPolicy.getParent());
        Files.write(oldPolicy, png);
        assertArrayEquals(png, read(outputPreviewCacheService));
        Path cache = outputStorage.previewFile(7, 11);
        Files.delete(cache);
        assertArrayEquals(png, read(outputPreviewCacheService));
        byte[] corrupt = png.clone();
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(cache, corrupt);
        assertArrayEquals(png, read(outputPreviewCacheService));
        verify(outputPreviewService, times(3)).create(any());
    }

    @Test void changedConfirmationCannotExposeOldCache() throws Exception {
        read(outputPreviewCacheService);
        ConfirmedOutput changed = new ConfirmedOutput(12, 3, "EXR", 4, Instant.EPOCH, "attempt-results/8/result");
        when(renderOutputRepository.findConfirmedByJobIdAndFrame(10, 3)).thenReturn(Optional.of(changed));
        assertEquals("OUTPUT_NOT_FOUND", assertThrows(BusinessException.class, () -> read(outputPreviewCacheService)).getErrorCode().getCode());
        Files.createDirectories(outputStorage.file(8).getParent());
        Files.write(outputStorage.file(8), new byte[]{5, 6, 7, 8});
        when(renderOutputRepository.findById(12L)).thenReturn(Optional.of(new RenderOutput(1L, 8L, changed.storagePath(), "EXR", 4, Instant.EPOCH)));
        try (var input = outputPreviewCacheService.open(10, changed)) { assertArrayEquals(png, input.readAllBytes()); }
        assertTrue(Files.exists(outputStorage.previewFile(8, 12)));
        verify(outputPreviewService, times(1)).create(outputStorage.file(8));
    }

    @Test void conversionFailureAndInvalidPngLeaveNoSuccessfulCacheAndAllowRetry() throws Exception {
        when(outputPreviewService.create(any())).thenThrow(new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                new IOException("변환 실패 검증")));
        assertThrows(BusinessException.class, () -> read(outputPreviewCacheService));
        assertFalse(Files.exists(outputStorage.previewFile(7, 11)));
        reset(outputPreviewService);
        when(outputPreviewService.create(any())).thenAnswer(invocation -> generated(new byte[]{1, 2}));
        assertThrows(BusinessException.class, () -> read(outputPreviewCacheService));
        assertFalse(Files.exists(outputStorage.previewFile(7, 11)));
        when(outputPreviewService.create(any())).thenAnswer(invocation -> generated(png));
        assertArrayEquals(png, read(outputPreviewCacheService));
    }

    @Test void publicationFailureRemovesStagingAndAllowsRetry() throws Exception {
        Path cache = outputStorage.previewFile(7, 11);
        when(outputPreviewService.create(any())).thenAnswer(invocation -> {
            Files.createDirectories(cache);
            return generated(png);
        });
        assertThrows(IOException.class, () -> read(outputPreviewCacheService));
        try (var files = Files.list(cache.getParent())) { assertEquals(List.of(cache), files.toList()); }
        Files.delete(cache);
        reset(outputPreviewService);
        when(outputPreviewService.create(any())).thenAnswer(invocation -> generated(png));
        assertArrayEquals(png, read(outputPreviewCacheService));
    }

    @Test void physicalStorageFailureIsNotTreatedAsCacheMiss() throws Exception {
        Files.createDirectories(outputStorage.previewFile(7, 11));
        assertThrows(IOException.class, () -> read(outputPreviewCacheService));
        verifyNoInteractions(outputPreviewService);
    }

    @Test void commitFailureClosesOpenedCacheAndPreservesCloseFailure() throws Exception {
        read(outputPreviewCacheService);
        var input = spy(new ByteArrayInputStream(png));
        OutputStorage trackedStorage = spy(outputStorage);
        doReturn(input).when(trackedStorage).openPreview(any());
        IOException closeFailure = new IOException("스트림 정리 실패 주입");
        doThrow(closeFailure).when(input).close();
        IllegalStateException commitFailure = new IllegalStateException("커밋 실패 주입");
        doNothing().doThrow(commitFailure).when(transactionManager).commit(any());
        var service = new OutputPreviewCacheService(outputPreviewService, trackedStorage, jobRepository,
                renderOutputRepository, transactionManager, mock(S3PreviewService.class));
        assertSame(commitFailure, assertThrows(IllegalStateException.class, () -> read(service)));
        verify(input).close();
        assertArrayEquals(new Throwable[]{closeFailure}, commitFailure.getSuppressed());
    }

    @Test void invalidCopiedPreviewKeepsBusinessContextAndRemovesStaging() throws Exception {
        OutputValidator outputValidator = spy(new OutputValidator());
        IOException invalidCause = new IOException("게시 전 검사 실패 주입");
        doCallRealMethod().doThrow(new BusinessException(OutputErrorCode.OUTPUT_INVALID, invalidCause))
                .when(outputValidator).validate(any());
        OutputStorage checkedStorage = new OutputStorage(new RenderGridProperties(directory,
                directory.resolve("outputs"), directory.resolve("analysis"), "blender"), outputValidator);
        var service = new OutputPreviewCacheService(outputPreviewService, checkedStorage, jobRepository,
                renderOutputRepository, transactionManager, mock(S3PreviewService.class));
        BusinessException failure = assertThrows(BusinessException.class, () -> read(service));
        assertEquals(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE, failure.getErrorCode());
        assertSame(invalidCause, failure.getCause().getCause());
        Path cache = checkedStorage.previewFile(7, 11);
        assertFalse(Files.exists(cache));
        try (var files = Files.list(cache.getParent())) { assertEquals(0, files.count()); }
    }

    @Test void deletedJobOrUnconfirmedOutputCannotUseEvenExistingCache() throws Exception {
        read(outputPreviewCacheService);
        when(renderOutputRepository.findConfirmedByJobIdAndFrame(10, 3)).thenReturn(Optional.empty());
        assertEquals("OUTPUT_NOT_FOUND", assertThrows(BusinessException.class, () -> read(outputPreviewCacheService)).getErrorCode().getCode());
        when(jobRepository.findByIdForUpdate(10)).thenReturn(Optional.empty());
        assertEquals("JOB_NOT_FOUND", assertThrows(BusinessException.class, () -> read(outputPreviewCacheService)).getErrorCode().getCode());
        verify(outputPreviewService, times(1)).create(any());
    }

    @Test @Tag("blender")
    void realBlenderCachePreservesMultilayerExrAndMeasuresRepeatedRequests() throws Exception {
        Path script = directory.resolve("fixture.py");
        try (var input = getClass().getResourceAsStream("/output/create_fixture.py")) { Files.copy(input, script); }
        Path log = directory.resolve("blender.log");
        String executable = System.getenv("BLENDER_EXECUTABLE");
        Process process = new ProcessBuilder(executable, "--background", "--factory-startup", "--disable-autoexec",
                "--python-exit-code", "20", "--python", script.toString(), "--", directory.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); }
                catch (IOException failure) { throw new IllegalStateException("테스트 로그를 읽을 수 없습니다.", failure); }
            });
        } finally { if (process.isAlive()) { process.destroyForcibly(); process.waitFor(); } }
        byte[] original = Files.readAllBytes(directory.resolve("OPEN_EXR_MULTILAYER-ZIP.exr"));
        Files.write(outputStorage.file(7), original);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(original);
        OutputPreviewService actualConverter = spy(new OutputPreviewService(new RenderGridProperties(directory,
                directory.resolve("outputs"), directory.resolve("analysis"), executable)));
        OutputPreviewCacheService actualCache = new OutputPreviewCacheService(actualConverter, outputStorage,
                jobRepository, renderOutputRepository, transactionManager, mock(S3PreviewService.class));
        long start = System.nanoTime();
        byte[] first = read(actualCache);
        long firstMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        start = System.nanoTime();
        for (int index = 0; index < 5; index++) assertArrayEquals(first, read(actualCache));
        long repeatMicros = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start) / 5;
        verify(actualConverter, times(1)).create(any());
        assertArrayEquals(hash, MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(outputStorage.file(7))));
        System.out.printf("EXR 미리보기 측정: 최초 %d ms, 반복 평균 %d us, 변환 1회/요청 6회%n", firstMillis, repeatMicros);
    }
}
