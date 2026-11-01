package io.rendergrid.server.domain.project.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum ProjectErrorCode implements ErrorCode {
    PROJECT_INVALID(HttpStatus.UNPROCESSABLE_ENTITY, "프로젝트 파일이 올바르지 않습니다."),
    PROJECT_LIMIT_EXCEEDED(HttpStatus.PAYLOAD_TOO_LARGE,
            "프로젝트의 업로드 크기, 압축 해제 크기 또는 항목 수 제한을 초과했습니다."),
    PROJECT_NOT_FOUND(HttpStatus.NOT_FOUND, "프로젝트를 찾을 수 없습니다.");

    private final HttpStatus status;
    private final String message;

    ProjectErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    @Override public HttpStatus getStatus() { return status; }
    @Override public String getCode() { return name(); }
    @Override public String getMessage() { return message; }
}
