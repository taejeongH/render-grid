package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.dto.OutputResponse;
import io.rendergrid.server.domain.output.service.OutputPreviewCacheService;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}/outputs")
public class OutputQueryController {
    private final OutputQueryService outputQueryService;
    private final OutputStorage outputStorage;
    private final OutputPreviewCacheService outputPreviewCacheService;

    public OutputQueryController(OutputQueryService outputQueryService, OutputStorage outputStorage,
                                 OutputPreviewCacheService outputPreviewCacheService) {
        this.outputQueryService = outputQueryService;
        this.outputStorage = outputStorage;
        this.outputPreviewCacheService = outputPreviewCacheService;
    }

    @GetMapping
    public List<OutputResponse> list(@PathVariable long jobId) {
        return outputQueryService.list(jobId).stream().map(OutputResponse::from).toList();
    }

    @GetMapping("/{frame}/download")
    public ResponseEntity<Resource> download(@PathVariable long jobId, @PathVariable int frame) throws IOException {
        ConfirmedOutput output = outputQueryService.get(jobId, frame);
        Resource resource = new FileSystemResource(outputStorage.confirmedFile(output.storagePath()));
        return ResponseEntity.ok().contentType(mediaType(output)).contentLength(resource.contentLength())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(output.fileName()).build().toString())
                .body(resource);
    }

    @GetMapping("/{frame}/preview")
    public void preview(@PathVariable long jobId, @PathVariable int frame, HttpServletResponse response) throws IOException {
        ConfirmedOutput output = outputQueryService.get(jobId, frame);
        // 전송 전에 확정 결과를 확인하고 캐시 또는 원본 스트림을 연다.
        try (InputStream input = "PNG".equals(output.fileFormat())
                ? Files.newInputStream(outputStorage.confirmedFile(output.storagePath()))
                : outputPreviewCacheService.open(jobId, output)) {
            response.setContentType(MediaType.IMAGE_PNG_VALUE);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            input.transferTo(response.getOutputStream());
        }
    }

    @GetMapping("/download")
    public void downloadZip(@PathVariable long jobId, HttpServletResponse response) throws IOException {
        List<ConfirmedOutput> outputs = outputQueryService.list(jobId);
        List<Path> files = new ArrayList<>();
        for (ConfirmedOutput output : outputs) files.add(outputStorage.confirmedFile(output.storagePath()));
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename("job-" + jobId + ".zip").build().toString());
        writeZip(outputs, files, response.getOutputStream());
    }

    private static void writeZip(List<ConfirmedOutput> outputs, List<Path> files, OutputStream stream) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(stream)) {
            for (int index = 0; index < outputs.size(); index++) {
                zip.putNextEntry(new ZipEntry(outputs.get(index).fileName()));
                Files.copy(files.get(index), zip);
                zip.closeEntry();
            }
        }
    }

    private static MediaType mediaType(ConfirmedOutput output) {
        return "PNG".equals(output.fileFormat()) ? MediaType.IMAGE_PNG : MediaType.parseMediaType("image/x-exr");
    }
}
