package io.rendergrid.server.domain.task.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum TaskErrorCode implements ErrorCode {
    TASK_NOT_FOUND(HttpStatus.NOT_FOUND, "해당 Job의 Task가 없습니다."),
    ATTEMPT_NOT_FOUND(HttpStatus.NOT_FOUND, "해당 Task의 Attempt가 없습니다."),
    ATTEMPT_LOG_NOT_FOUND(HttpStatus.NOT_FOUND, "아직 저장된 실행 로그가 없습니다."),
    TASK_OWNERSHIP_INVALID(HttpStatus.CONFLICT, "현재 실행 소유권이 유효하지 않습니다."),
    TASK_EXECUTION_REPORT_CONFLICT(HttpStatus.CONFLICT, "이미 저장된 실행 보고 또는 로그와 내용이 다릅니다.");

    private final HttpStatus status;
    private final String message;

    TaskErrorCode(HttpStatus status, String message) { this.status = status; this.message = message; }
    @Override public HttpStatus getStatus() { return status; }
    @Override public String getCode() { return name(); }
    @Override public String getMessage() { return message; }
}
