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

    /**
     * 업무 오류 코드의 고정 상태·메시지만 반환하고 원인·정리 예외는 서버 로그에 보존한다.
     */
    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ApiError> business(BusinessException failure) {
        if (failure.getCause() != null || failure.getSuppressed().length > 0) {
            log.warn("비즈니스 요청 처리 또는 정리 중 오류가 발생했습니다.", failure);
        }
        ErrorCode code = failure.getErrorCode();
        return ResponseEntity.status(code.getStatus()).body(new ApiError(code.getCode(), code.getMessage()));
    }

    /**
     * multipart 파싱 실패와 저장소 I/O 장애를 원인 체인으로 구분해 잘못된 요청과 서버 오류로 처리한다.
     */
    @ExceptionHandler(MultipartException.class)
    ResponseEntity<ApiError> multipart(MultipartException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof FileSystemException || cause instanceof UncheckedIOException) return unexpected(failure);
        }
        log.warn("multipart 요청을 읽을 수 없습니다.", failure);
        ErrorCode code = CommonErrorCode.INVALID_REQUEST;
        return ResponseEntity.status(code.getStatus()).body(new ApiError(code.getCode(), code.getMessage()));
    }

    /**
     * 처리되지 않은 장애의 원본 예외는 기록하되 내부 정보를 공개 응답에 포함하지 않는다.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception failure) {
        log.error("요청 처리 중 서버 오류가 발생했습니다.", failure);
        ErrorCode code = CommonErrorCode.INTERNAL_SERVER_ERROR;
        return ResponseEntity.status(code.getStatus()).body(new ApiError(code.getCode(), code.getMessage()));
    }

    /**
     * 프레임워크의 상태·헤더를 유지하면서 공통 오류 응답으로 변환하고 업로드 상한 초과를 구분한다.
     */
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
