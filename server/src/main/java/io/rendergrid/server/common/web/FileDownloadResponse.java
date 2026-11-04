package io.rendergrid.server.common.web;

import java.io.IOException;
import java.nio.charset.Charset;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

public final class FileDownloadResponse {
    private FileDownloadResponse() {}

    /**
     * 원본 리소스를 첨부 응답으로 제공한다. charset이 null이면 파일명 인코딩을 명시하지 않는다.
     */
    public static ResponseEntity<Resource> attachment(Resource resource, MediaType mediaType,
                                                       String fileName, Charset charset) throws IOException {
        ContentDisposition.Builder disposition = ContentDisposition.attachment();
        if (charset == null) disposition.filename(fileName);
        else disposition.filename(fileName, charset);
        return ResponseEntity.ok().contentType(mediaType).contentLength(resource.contentLength())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.build().toString())
                .body(resource);
    }
}
