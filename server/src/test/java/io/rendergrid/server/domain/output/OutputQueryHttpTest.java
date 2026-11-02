package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.OutputQueryController;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.service.OutputPreviewService;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.ServletOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OutputQueryHttpTest {
    @TempDir Path directory;
    OutputQueryService outputQueryService = mock(OutputQueryService.class);
    OutputPreviewService outputPreviewService = mock(OutputPreviewService.class);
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
                new OutputStorage(new RenderGridProperties(directory, directory, directory, "blender")), outputPreviewService))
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
        verifyNoInteractions(outputPreviewService);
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

    @Test void convertsExrIntoSeparatePngAndCleansCopyAfterResponse() throws Exception {
        Path workspace = Files.createDirectory(directory.resolve("preview"));
        Files.write(workspace.resolve("preview.png"), pngBytes);
        when(outputPreviewService.create(directory.resolve("exr"))).thenReturn(new OutputPreviewService.Preview(workspace));
        mvc.perform(get("/api/v1/jobs/10/outputs/3/preview")).andExpect(status().isOk()).andExpect(content().bytes(pngBytes));
        assertFalse(Files.exists(workspace));
        assertArrayEquals(exrBytes, Files.readAllBytes(directory.resolve("exr")));
    }

    @Test void reportsPreviewFailureWithoutBlockingOriginalAndMissingFilesDoNotReturnSuccessfulZip() throws Exception {
        when(outputPreviewService.create(any())).thenThrow(new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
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

    @Test void clientDisconnectStillCleansPreviewAndPreservesOriginal() throws Exception {
        Path workspace = Files.createDirectory(directory.resolve("disconnected-preview"));
        Files.write(workspace.resolve("preview.png"), pngBytes);
        when(outputPreviewService.create(directory.resolve("exr"))).thenReturn(new OutputPreviewService.Preview(workspace));
        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream stream = mock(ServletOutputStream.class);
        when(response.getOutputStream()).thenReturn(stream);
        doThrow(new IOException("클라이언트 연결이 종료되었습니다.")).when(stream).write(any(byte[].class), anyInt(), anyInt());
        OutputQueryController controller = new OutputQueryController(outputQueryService,
                new OutputStorage(new RenderGridProperties(directory, directory, directory, "blender")), outputPreviewService);
        assertThrows(IOException.class, () -> controller.preview(10, 3, response));
        assertFalse(Files.exists(workspace));
        assertArrayEquals(exrBytes, Files.readAllBytes(directory.resolve("exr")));
    }
}
