package io.rendergrid.server.common.web;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.OutputQueryController;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.service.OutputPreviewCacheService;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import io.rendergrid.server.domain.output.service.OutputReadService;
import io.rendergrid.server.domain.project.controller.ProjectController;
import io.rendergrid.server.domain.project.dto.ProjectArchiveFile;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.project.service.ProjectService;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileDownloadHttpTest {
    @TempDir static Path directory;
    static ConfigurableApplicationContext context;
    static URI base;

    @Configuration(proxyBeanMethods = false)
    @Profile("file-download-http-test")
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            FlywayAutoConfiguration.class})
    @Import({ProjectController.class, OutputQueryController.class, GlobalExceptionHandler.class})
    static class HttpConfiguration {
        @Bean ProjectDeletionService projectDeletionService() { return mock(ProjectDeletionService.class); }
        @Bean ProjectService projectService() { return mock(ProjectService.class); }
        @Bean OutputQueryService outputQueryService() { return mock(OutputQueryService.class); }
        @Bean OutputReadService outputReadService() { return mock(OutputReadService.class); }
        @Bean OutputPreviewCacheService outputPreviewCacheService() { return mock(OutputPreviewCacheService.class); }
    }

    @BeforeAll
    static void start() {
        context = new SpringApplicationBuilder(HttpConfiguration.class).profiles("file-download-http-test")
                .web(WebApplicationType.SERVLET).run("--server.address=127.0.0.1", "--server.port=0");
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port"));
    }

    @AfterAll
    static void stop() { if (context != null) context.close(); }

    @Test
    void preservesUtf8ProjectFilenameHeadersAndOriginalArchiveOnRepeatedDownloads() throws Exception {
        Path archivePath = directory.resolve("project.zip");
        byte[] archiveBytes;
        try (var bytes = new ByteArrayOutputStream()) {
            try (var zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("main.blend"));
                zip.write(new byte[]{0, 1, 2, (byte) 255});
                zip.closeEntry();
            }
            archiveBytes = bytes.toByteArray();
        }
        Files.write(archivePath, archiveBytes);
        when(context.getBean(ProjectService.class).getProjectArchive(10))
                .thenReturn(new ProjectArchiveFile(archivePath, "렌더 프로젝트.zip"));
        String disposition = "attachment; filename=\"_____ _________.zip\"; "
                + "filename*=UTF-8''%EB%A0%8C%EB%8D%94%20%ED%94%84%EB%A1%9C%EC%A0%9D%ED%8A%B8.zip";
        for (int index = 0; index < 2; index++) {
            assertDownload("/api/v1/internal/projects/10/archive", "application/zip", disposition, archiveBytes);
        }
        assertArrayEquals(archiveBytes, Files.readAllBytes(archivePath));
    }

    @Test
    void preservesPngAndExrHeadersAndOriginalBytesOnRepeatedDownloads() throws Exception {
        // 파일 검증은 서비스 책임이며 여기서는 바이너리 응답이 바이트를 바꾸지 않는지 확인한다.
        byte[][] originalBytes = {{(byte) 137, 80, 78, 71, 13, 10, 26, 10, 0, (byte) 255},
                {118, 47, 49, 1, 0, (byte) 255, 10, 20}};
        for (int index = 0; index < originalBytes.length; index++) {
            String format = index == 0 ? "PNG" : "EXR";
            int frame = index == 0 ? -2 : 3;
            Path outputPath = directory.resolve(format);
            Files.write(outputPath, originalBytes[index]);
            ConfirmedOutput output = new ConfirmedOutput(index + 1, frame, format, originalBytes[index].length,
                    Instant.EPOCH, format);
            when(context.getBean(OutputQueryService.class).get(10, frame)).thenReturn(output);
            when(context.getBean(OutputReadService.class).resource(10, output))
                    .thenReturn(new FileSystemResource(outputPath));
            for (int repeat = 0; repeat < 2; repeat++) {
                assertDownload("/api/v1/jobs/10/outputs/" + frame + "/download",
                        index == 0 ? "image/png" : "image/x-exr",
                        "attachment; filename=\"frame-" + frame + (index == 0 ? ".png\"" : ".exr\""), originalBytes[index]);
            }
            assertArrayEquals(originalBytes[index], Files.readAllBytes(outputPath));
        }
    }

    @Test
    void preservesNotFoundAndStorageFailureResponsesWithoutAttachmentHeaders() throws Exception {
        when(context.getBean(ProjectService.class).getProjectArchive(404))
                .thenThrow(new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND));
        when(context.getBean(OutputQueryService.class).get(10, 404))
                .thenThrow(new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND));
        when(context.getBean(ProjectService.class).getProjectArchive(500))
                .thenReturn(new ProjectArchiveFile(directory.resolve("missing.zip"), "missing.zip"));
        ConfirmedOutput missingOutput = new ConfirmedOutput(500, 500, "PNG", 1, Instant.EPOCH, "missing-output");
        when(context.getBean(OutputQueryService.class).get(10, 500)).thenReturn(missingOutput);
        when(context.getBean(OutputReadService.class).resource(10, missingOutput))
                .thenThrow(new IOException("결과 파일을 읽을 수 없습니다."));
        assertError("/api/v1/internal/projects/404/archive", 404, "PROJECT_NOT_FOUND");
        assertError("/api/v1/jobs/10/outputs/404/download", 404, "OUTPUT_NOT_FOUND");
        assertError("/api/v1/internal/projects/500/archive", 500, "INTERNAL_SERVER_ERROR");
        assertError("/api/v1/jobs/10/outputs/500/download", 500, "INTERNAL_SERVER_ERROR");
    }

    private static HttpResponse<byte[]> download(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(base.resolve(path)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private static void assertDownload(String path, String mediaType, String disposition, byte[] expectedBytes) throws Exception {
        HttpResponse<byte[]> response = download(path);
        assertEquals(200, response.statusCode());
        assertEquals(mediaType, response.headers().firstValue("Content-Type").orElseThrow());
        assertEquals(String.valueOf(expectedBytes.length), response.headers().firstValue("Content-Length").orElseThrow());
        assertEquals(disposition, response.headers().firstValue("Content-Disposition").orElseThrow());
        assertArrayEquals(expectedBytes, response.body());
    }

    private static void assertError(String path, int status, String code) throws Exception {
        HttpResponse<byte[]> response = download(path);
        assertEquals(status, response.statusCode());
        assertEquals("application/json", response.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(new String(response.body(), StandardCharsets.UTF_8).contains("\"code\":\"" + code + "\""));
        assertTrue(response.headers().firstValue("Content-Disposition").isEmpty());
    }
}
