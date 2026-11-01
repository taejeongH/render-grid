package io.rendergrid.server.common.exception;

import java.io.UncheckedIOException;
import java.nio.file.FileSystemException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ApiError> business(BusinessException failure) {
        if (failure.getCause() != null || failure.getSuppressed().length > 0) {
            log.warn("비즈니스 요청 처리 또는 정리 중 오류가 발생했습니다.", failure);
        }
        ErrorCode code = failure.getErrorCode();
        return ResponseEntity.status(code.getStatus()).body(new ApiError(code.getCode(), failure.getMessage()));
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<ApiError> multipart(MultipartException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof FileSystemException || cause instanceof UncheckedIOException) return unexpected(failure);
        }
        log.warn("multipart 요청을 읽을 수 없습니다.", failure);
        ErrorCode code = CommonErrorCode.INVALID_REQUEST;
        return ResponseEntity.status(code.getStatus()).body(new ApiError(code.getCode(), code.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception failure) {
        log.error("요청 처리 중 서버 오류가 발생했습니다.", failure);
        ErrorCode code = CommonErrorCode.INTERNAL_SERVER_ERROR;
        return ResponseEntity.status(code.getStatus()).body(new ApiError(code.getCode(), code.getMessage()));
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception failure, Object body, HttpHeaders headers,
                                                              HttpStatusCode status, WebRequest request) {
        // 프레임워크가 정한 HTTP 상태와 헤더를 유지하고 응답 본문만 공통 형식으로 바꾼다.
        ErrorCode code;
        if (failure instanceof MaxUploadSizeExceededException) {
            code = CommonErrorCode.UPLOAD_LIMIT_EXCEEDED;
        } else if (status.is5xxServerError()) {
            log.error("HTTP 요청 처리 중 서버 오류가 발생했습니다.", failure);
            code = CommonErrorCode.INTERNAL_SERVER_ERROR;
        } else {
            log.debug("HTTP 요청이 올바르지 않습니다.", failure);
            code = CommonErrorCode.INVALID_REQUEST;
        }
        return super.handleExceptionInternal(failure, new ApiError(code.getCode(), code.getMessage()), headers, status, request);
    }
}
