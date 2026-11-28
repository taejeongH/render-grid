package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.OutputQueryController;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import io.rendergrid.server.domain.output.service.OutputPreviewCacheService;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputReadService;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.config.S3ReadProperties;
import org.springframework.beans.factory.ObjectProvider;
import io.rendergrid.server.domain.output.service.OutputValidator;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.ServletOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import java.util.List;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.core.io.Resource;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OutputQueryHttpTest {
    private OutputReadService reader(OutputStorage outputStorage) {
        @SuppressWarnings("unchecked") ObjectProvider<S3PutGateway> provider=mock(ObjectProvider.class);
        return new OutputReadService(outputQueryService,outputStorage,provider,new S3PutProperties(false,null,null,null,null,null,null,0),new S3ReadProperties(false));
    }
    @Test void refusesS3DownloadPreviewAndMixedZipBeforeOpeningLocalFiles() throws Exception {
        var s3 = new ConfirmedOutput(3, 4, "PNG", 68, Instant.EPOCH, null, null,
                ResultStorageBackend.S3);
        when(outputQueryService.get(10, 4)).thenReturn(s3);
        when(outputQueryService.list(10)).thenReturn(List.of(png, s3));
        for (String path : List.of("/api/v1/jobs/10/outputs/4/download", "/api/v1/jobs/10/outputs/4/preview", "/api/v1/jobs/10/outputs/download"))
            mvc.perform(get(path)).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("OUTPUT_STORAGE_UNAVAILABLE"));
        verifyNoInteractions(outputPreviewCacheService);
        mvc.perform(get("/api/v1/jobs/10/outputs")).andExpect(status().isOk())
                .andExpect(jsonPath("$[1].storageBackend").doesNotExist()).andExpect(jsonPath("$[1].storagePath").doesNotExist());
    }
    @TempDir Path directory;
    OutputQueryService outputQueryService = mock(OutputQueryService.class);
    OutputPreviewCacheService outputPreviewCacheService = mock(OutputPreviewCacheService.class);
    MockMvc mvc;
    ConfirmedOutput png;
    ConfirmedOutput exr;
    byte[] pngBytes;
    byte[] exrBytes = new byte[]{118, 47, 49, 1, 10, 20, 30};

    @BeforeEach void setup() throws Exception {
        pngBytes = OutputValidatorTest.png();
        Files.write(directory.resolve("png"), pngBytes);
        Files.write(directory.resolve("exr"), exrBytes);
        png = new ConfirmedOutput(1, -2, "PNG", pngBytes.length, Instant.EPOCH, "png");
        exr = new ConfirmedOutput(2, 3, "EXR", exrBytes.length, Instant.EPOCH, "exr");
        when(outputQueryService.list(10)).thenReturn(List.of(png, exr));
        when(outputQueryService.get(10, -2)).thenReturn(png);
        when(outputQueryService.get(10, 3)).thenReturn(exr);
        mvc = MockMvcBuilders.standaloneSetup(new OutputQueryController(outputQueryService,
                reader(new OutputStorage(new RenderGridProperties(directory, directory, directory, "blender"), new OutputValidator())), outputPreviewCacheService))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test void listsOnlyPublicMetadataAndDownloadsOriginalBytesRepeatedly() throws Exception {
        mvc.perform(get("/api/v1/jobs/10/outputs")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].frameNumber").value(-2))
                .andExpect(jsonPath("$[0].storagePath").doesNotExist())
                .andExpect(jsonPath("$[1].fileFormat").value("EXR"));
        for (int index = 0; index < 2; index++) {
            mvc.perform(get("/api/v1/jobs/10/outputs/3/download")).andExpect(status().isOk())
                    .andExpect(content().contentType("image/x-exr"))
                    .andExpect(header().string("Content-Disposition", "attachment; filename=\"frame-3.exr\""))
                    .andExpect(content().bytes(exrBytes));
        }
        assertArrayEquals(exrBytes, Files.readAllBytes(directory.resolve("exr")));
    }

    @Test void streamsPngDirectlyAndZipContainsOnlyConfirmedOriginals() throws Exception {
        mvc.perform(get("/api/v1/jobs/10/outputs/-2/preview")).andExpect(status().isOk()).andExpect(content().contentType("image/png"))
                .andExpect(content().bytes(pngBytes));
        verifyNoInteractions(outputPreviewCacheService);
        byte[] zipBytes = mvc.perform(get("/api/v1/jobs/10/outputs/download")).andExpect(status().isOk())
                .andExpect(content().contentType("application/zip")).andReturn().getResponse().getContentAsByteArray();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            assertEquals("frame--2.png", zip.getNextEntry().getName());
            assertArrayEquals(pngBytes, zip.readAllBytes());
            assertEquals("frame-3.exr", zip.getNextEntry().getName());
            assertArrayEquals(exrBytes, zip.readAllBytes());
            assertNull(zip.getNextEntry());
        }
    }

    @Test void streamsCachedExrPreviewAndClosesInputAfterResponse() throws Exception {
        var input = spy(new ByteArrayInputStream(pngBytes));
        when(outputPreviewCacheService.open(10, exr)).thenReturn(input);
        mvc.perform(get("/api/v1/jobs/10/outputs/3/preview")).andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(content().bytes(pngBytes));
        verify(input).close();
        assertArrayEquals(exrBytes, Files.readAllBytes(directory.resolve("exr")));
    }

    @Test void reportsPreviewFailureWithoutBlockingOriginalAndMissingFilesDoNotReturnSuccessfulZip() throws Exception {
        when(outputPreviewCacheService.open(eq(10L), any())).thenThrow(new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                new IOException("서버 내부 경로")));
        mvc.perform(get("/api/v1/jobs/10/outputs/3/preview")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("OUTPUT_PREVIEW_UNAVAILABLE"));
        mvc.perform(get("/api/v1/jobs/10/outputs/3/download")).andExpect(status().isOk()).andExpect(content().bytes(exrBytes));
        Files.delete(directory.resolve("exr"));
        mvc.perform(get("/api/v1/jobs/10/outputs/download")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"));
    }

    @Test void emptyZipIsValidAndUnconfirmedFrameReturns404() throws Exception {
        when(outputQueryService.list(10)).thenReturn(List.of());
        byte[] bytes = mvc.perform(get("/api/v1/jobs/10/outputs/download")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) { assertNull(zip.getNextEntry()); }
        when(outputQueryService.get(10, 4)).thenThrow(new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND));
        mvc.perform(get("/api/v1/jobs/10/outputs/4/download")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("OUTPUT_NOT_FOUND"));
    }

    @Test void clientDisconnectClosesInputAndPreservesOriginal() throws Exception {
        var input = spy(new ByteArrayInputStream(pngBytes));
        when(outputPreviewCacheService.open(10, exr)).thenReturn(input);
        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream stream = mock(ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(stream);
        doThrow(new IOException("클라이언트 연결이 종료되었습니다.")).when(stream).write(any(byte[].class), anyInt(), anyInt());
        OutputQueryController controller = new OutputQueryController(outputQueryService,
                reader(new OutputStorage(new RenderGridProperties(directory, directory, directory, "blender"), new OutputValidator())), outputPreviewCacheService);
        assertThrows(IOException.class, () -> controller.preview(10, 3, response));
        verify(input).close();
        assertArrayEquals(exrBytes, Files.readAllBytes(directory.resolve("exr")));
    }

    @Test void zipClosesEachOriginalAndStopsOpeningFilesAfterReadFailure() throws Exception {
        OutputStorage outputStorage = mock(OutputStorage.class);
        Resource pngResource = mock(Resource.class);
        Resource exrResource = mock(Resource.class);
        when(outputStorage.confirmedResource("png")).thenReturn(pngResource);
        when(outputStorage.confirmedResource("exr")).thenReturn(exrResource);
        var pngInput = spy(new ByteArrayInputStream(pngBytes));
        var exrInput = spy(new ByteArrayInputStream(exrBytes));
        when(pngResource.getInputStream()).thenReturn(pngInput);
        when(exrResource.getInputStream()).thenReturn(exrInput);
        var controller = new OutputQueryController(outputQueryService, reader(outputStorage), outputPreviewCacheService);
        controller.downloadZip(10, new MockHttpServletResponse());
        verify(pngInput).close();
        verify(exrInput).close();

        var failedInput = spy(new ByteArrayInputStream(pngBytes));
        IOException readFailure = new IOException("원본 읽기 실패 주입");
        doThrow(readFailure).when(failedInput).transferTo(any());
        when(pngResource.getInputStream()).thenReturn(failedInput);
        assertSame(readFailure, assertThrows(IOException.class,
                () -> controller.downloadZip(10, new MockHttpServletResponse())));
        verify(failedInput).close();
        verify(exrResource, times(1)).getInputStream();
        assertArrayEquals(pngBytes, Files.readAllBytes(directory.resolve("png")));
        assertArrayEquals(exrBytes, Files.readAllBytes(directory.resolve("exr")));
    }
    @Test void namedDownloadsAndZipPreserveOriginalBytes() throws Exception {
        var named = new ConfirmedOutput(1, -2, "PNG", pngBytes.length, Instant.EPOCH, "png", "EJD_001");
        when(outputQueryService.list(10)).thenReturn(List.of(named)); when(outputQueryService.get(10, -2)).thenReturn(named);
        mvc.perform(get("/api/v1/jobs/10/outputs/-2/download"))
            .andExpect(header().string("Content-Disposition", "attachment; filename=\"EJD_001.-0002.png\""))
            .andExpect(content().bytes(pngBytes));
        byte[] bytes = mvc.perform(get("/api/v1/jobs/10/outputs/download"))
            .andExpect(header().string("Content-Disposition", "attachment; filename=\"job-10.zip\""))
            .andReturn().getResponse().getContentAsByteArray();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            assertEquals("EJD_001.-0002.png", zip.getNextEntry().getName()); assertArrayEquals(pngBytes, zip.readAllBytes());
        }
    }
    @Test void framePaddingAndLegacyNames() {
        int[] frames = {-1048574, -1, 0, 1, 1048574};
        String[] suffixes = {"-1048574", "-0001", "0000", "0001", "1048574"};
        for (int i = 0; i < frames.length; i++) {
            assertEquals("EJD_001." + suffixes[i] + ".exr", new ConfirmedOutput(1, frames[i], "EXR", 1, Instant.EPOCH, "unused", "EJD_001").fileName());
            assertEquals("frame-" + frames[i] + ".exr", new ConfirmedOutput(1, frames[i], "EXR", 1, Instant.EPOCH, "unused").fileName());
        }
    }

    @Test void sameDownloadNameDoesNotCollideWithAttemptStorage() throws Exception {
        var storage = new OutputStorage(new RenderGridProperties(directory, directory, directory, "blender"), new OutputValidator());
        Path first = storage.stage(new ByteArrayInputStream(pngBytes));
        Path second = storage.stage(new ByteArrayInputStream(exrBytes));
        storage.install(100, first); storage.install(101, second);
        assertNotEquals(storage.relativePath(100), storage.relativePath(101));
        assertArrayEquals(pngBytes, Files.readAllBytes(storage.file(100)));
        assertArrayEquals(exrBytes, Files.readAllBytes(storage.file(101)));
        assertEquals(new ConfirmedOutput(1, 1, "EXR", 1, Instant.EPOCH, storage.relativePath(100), "Same").fileName(),
                new ConfirmedOutput(2, 1, "EXR", 1, Instant.EPOCH, storage.relativePath(101), "Same").fileName());
    }

    @Test void displayPrefixDoesNotChangeRecoveryFingerprint() {
        Job legacy = new Job(1L, "main.blend", "Scene", 1, 1, JobStatus.PENDING, Instant.EPOCH, null, null);
        Job named = new Job(1L, "main.blend", "Scene", 1, 1, JobStatus.PENDING, Instant.EPOCH, null, null, "EJD_001");
        Task task = mock(Task.class);
        when(task.getId()).thenReturn(42L); when(task.getFrameNumber()).thenReturn(1); when(task.getExecutionRound()).thenReturn(1);
        assertEquals(RecoveryCredential.fingerprint(legacy, task), RecoveryCredential.fingerprint(named, task));
    }

}
