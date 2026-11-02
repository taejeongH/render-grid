package io.rendergrid.server.domain.task.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum TaskErrorCode implements ErrorCode {
    TASK_OWNERSHIP_INVALID(HttpStatus.CONFLICT, "현재 실행 소유권이 유효하지 않습니다.");

    private final HttpStatus status;
    private final String message;

    TaskErrorCode(HttpStatus status, String message) { this.status = status; this.message = message; }
    @Override public HttpStatus getStatus() { return status; }
    @Override public String getCode() { return name(); }
    @Override public String getMessage() { return message; }
}
