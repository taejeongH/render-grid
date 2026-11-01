package io.rendergrid.server.domain.project.exception;

import io.rendergrid.server.common.exception.ApiError;
import io.rendergrid.server.domain.project.controller.ProjectController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice(assignableTypes = ProjectController.class)
public class ProjectErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(ProjectErrorHandler.class);

    @ExceptionHandler(ProjectException.class)
    ResponseEntity<ApiError> project(ProjectException failure) {
        if (failure.getCause() != null || failure.getSuppressed().length > 0) {
            log.warn("프로젝트 검증 또는 정리 중 오류가 발생했습니다.", failure);
        }
        return ResponseEntity.status(failure.getStatus()).body(new ApiError(failure.getCode(), failure.getMessage()));
    }

    @ExceptionHandler({MissingServletRequestPartException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiError> badRequest(Exception failure) {
        log.debug("프로젝트 요청 형식이 올바르지 않습니다.", failure);
        return ResponseEntity.badRequest().body(new ApiError("INVALID_REQUEST", "프로젝트 요청 형식과 file 필드를 확인해 주세요."));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> internal(Exception failure) {
        log.error("프로젝트 처리 중 서버 오류가 발생했습니다.", failure);
        return ResponseEntity.internalServerError().body(new ApiError("PROJECT_STORAGE_ERROR",
                "프로젝트를 저장하거나 조회하지 못했습니다."));
    }
}
