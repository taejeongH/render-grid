package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.dto.OutputResponse;
import io.rendergrid.server.domain.output.service.OutputPreviewService;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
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
    private final OutputPreviewService outputPreviewService;

    public OutputQueryController(OutputQueryService outputQueryService, OutputStorage outputStorage,
                                 OutputPreviewService outputPreviewService) {
        this.outputQueryService = outputQueryService;
        this.outputStorage = outputStorage;
        this.outputPreviewService = outputPreviewService;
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
        Path original = outputStorage.confirmedFile(output.storagePath());
        // 변환과 오류 응답은 스트림을 시작하기 전에 완료하고 전송 종료 시 사본을 정리한다.
        OutputPreviewService.Preview preview = "PNG".equals(output.fileFormat()) ? null : outputPreviewService.create(original);
        try (preview) {
            Path file = preview == null ? original : preview.file();
            response.setContentType(MediaType.IMAGE_PNG_VALUE);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            Files.copy(file, response.getOutputStream());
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
