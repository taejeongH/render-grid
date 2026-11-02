package io.rendergrid.server.domain.worker.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum WorkerErrorCode implements ErrorCode {
    WORKER_NOT_FOUND(HttpStatus.NOT_FOUND, "Worker를 찾을 수 없습니다.");
    private final HttpStatus status;
    private final String message;
    WorkerErrorCode(HttpStatus status, String message) { this.status = status; this.message = message; }
    @Override public HttpStatus getStatus() { return status; }
    @Override public String getCode() { return name(); }
    @Override public String getMessage() { return message; }
}
