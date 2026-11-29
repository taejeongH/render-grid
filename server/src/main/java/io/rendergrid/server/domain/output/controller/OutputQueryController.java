package io.rendergrid.server.domain.output.controller;

import io.rendergrid.server.common.web.FileDownloadResponse;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.dto.OutputResponse;
import io.rendergrid.server.domain.output.service.OutputPreviewCacheService;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import io.rendergrid.server.domain.output.service.OutputReadService;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;

@RestController
@RequestMapping("/api/v1/jobs/{jobId}/outputs")
public class OutputQueryController {
    private final OutputQueryService outputQueryService;
    private final OutputReadService outputReadService;
    private final OutputPreviewCacheService outputPreviewCacheService;

    public OutputQueryController(OutputQueryService outputQueryService, OutputReadService outputReadService,
                                 OutputPreviewCacheService outputPreviewCacheService) {
        this.outputQueryService = outputQueryService;
        this.outputReadService = outputReadService;
        this.outputPreviewCacheService = outputPreviewCacheService;
    }

    @GetMapping
    public List<OutputResponse> list(@PathVariable long jobId) {
        return outputQueryService.list(jobId).stream().map(OutputResponse::from).toList();
    }

    /**
     * DB에 확정된 프레임의 원본 파일을 그대로 제공하고 형식과 크기 및 첨부 이름을 지정한다.
     */
    @GetMapping("/{frame}/download")
    public ResponseEntity<Resource> download(@PathVariable long jobId, @PathVariable int frame,
            @RequestHeader(value=HttpHeaders.RANGE,required=false) String range) throws IOException {
        ConfirmedOutput output = outputQueryService.get(jobId, frame);
        outputReadService.rejectRange(output,range);
        Resource resource = outputReadService.resource(jobId,output);
        if(output.storageBackend()==ResultStorageBackend.S3)return ResponseEntity.ok().contentType(mediaType(output)).contentLength(output.fileSize())
                .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(output.fileName()).build().toString())
                .header(HttpHeaders.ACCEPT_RANGES,"none").body(resource);
        return FileDownloadResponse.attachment(resource, mediaType(output), output.fileName(), null);
    }
    public ResponseEntity<Resource> download(long jobId,int frame) throws IOException {return download(jobId,frame,null);}

    /**
     * PNG는 원본을 읽고 EXR은 별도 PNG 캐시를 사용해 표시하며 원본 결과를 변경하지 않는다.
     */
    @GetMapping("/{frame}/preview")
    public void preview(@PathVariable long jobId, @PathVariable int frame, HttpServletResponse response,
            @RequestHeader(value=HttpHeaders.RANGE,required=false) String range) throws IOException {
        ConfirmedOutput output = outputQueryService.get(jobId, frame);
        outputReadService.rejectRange(output,range);
        if(!"PNG".equals(output.fileFormat()))output.requireDiskReader();
        // 전송 전에 확정 결과를 확인하고 캐시 또는 원본 스트림을 연다.
        try (InputStream input = "PNG".equals(output.fileFormat())
                ? outputReadService.png(jobId,output)
                : outputPreviewCacheService.open(jobId, output)) {
            response.setContentType(MediaType.IMAGE_PNG_VALUE);
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            input.transferTo(response.getOutputStream());
        }
    }
    public void preview(long jobId,int frame,HttpServletResponse response) throws IOException {preview(jobId,frame,response,null);}

    /**
     * 확정 성공 목록의 읽기 리소스를 먼저 확인하고 원본을 ZIP으로 스트리밍한다.
     * 부분 완료·취소 Job도 이미 성공한 프레임은 포함하며 전체 ZIP을 메모리에 만들지 않는다.
     */
    @GetMapping("/download")
    public void downloadZip(@PathVariable long jobId, HttpServletResponse response,
            @RequestHeader(value=HttpHeaders.RANGE,required=false) String range) throws IOException {
        List<ConfirmedOutput> outputs = outputQueryService.list(jobId);
        for(ConfirmedOutput output:outputs)outputReadService.rejectRange(output,range);
        List<Resource> files = new ArrayList<>();
        for (ConfirmedOutput output : outputs) files.add(outputReadService.resource(jobId,output));
        outputReadService.recheckZip(jobId,outputs);
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename("job-" + jobId + ".zip").build().toString());
        try{writeZip(outputs, files, response.getOutputStream());}
        catch(IOException | RuntimeException failure){if(!response.isCommitted())response.reset();throw failure;}
    }
    public void downloadZip(long jobId,HttpServletResponse response) throws IOException {downloadZip(jobId,response,null);}

    /**
     * 확정 결과의 프레임별 이름으로 원본 바이트를 순차 전송하고 각 입력 스트림과 ZIP 항목을 닫는다.
     */
    private static void writeZip(List<ConfirmedOutput> outputs, List<Resource> files, OutputStream stream) throws IOException {
        // 첫 GET 실패는 ZIP 바이트를 쓰기 전에 전달한다. 이후 실패는 부분 전송일 수 있다.
        try(InputStream first=files.isEmpty()?InputStream.nullInputStream():files.getFirst().getInputStream();ZipOutputStream zip = new ZipOutputStream(stream)) {
            if(!files.isEmpty()){zip.putNextEntry(new ZipEntry(outputs.getFirst().fileName()));first.transferTo(zip);zip.closeEntry();}
            for (int index = 1; index < outputs.size(); index++) {
                zip.putNextEntry(new ZipEntry(outputs.get(index).fileName()));
                try (InputStream input = files.get(index).getInputStream()) { input.transferTo(zip); }
                zip.closeEntry();
            }
        }
    }

    private static MediaType mediaType(ConfirmedOutput output) {
        return "PNG".equals(output.fileFormat()) ? MediaType.IMAGE_PNG : MediaType.parseMediaType("image/x-exr");
    }
}
