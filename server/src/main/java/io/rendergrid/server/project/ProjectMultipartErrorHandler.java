package io.rendergrid.server.project;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

// multipart 파싱 실패는 Controller가 선택되기 전에 발생하므로 전역에서 처리한다.
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ProjectMultipartErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(ProjectMultipartErrorHandler.class);

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ProjectErrorHandler.ApiError> limit(MaxUploadSizeExceededException failure) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(new ProjectErrorHandler.ApiError(
                "PROJECT_LIMIT_EXCEEDED", "프로젝트 업로드 크기 제한을 초과했습니다."));
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<ProjectErrorHandler.ApiError> badRequest(MultipartException failure) {
        log.debug("multipart 요청을 읽을 수 없습니다.", failure);
        return ResponseEntity.badRequest().body(new ProjectErrorHandler.ApiError(
                "INVALID_REQUEST", "프로젝트 요청 형식과 file 필드를 확인해 주세요."));
    }
}
