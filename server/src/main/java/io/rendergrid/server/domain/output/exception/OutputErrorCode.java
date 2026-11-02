package io.rendergrid.server.domain.output.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum OutputErrorCode implements ErrorCode {
    OUTPUT_NOT_UPLOADED(HttpStatus.UNPROCESSABLE_CONTENT, "업로드된 결과 파일이 없습니다."),
    OUTPUT_INVALID(HttpStatus.UNPROCESSABLE_CONTENT, "결과 파일이 비어 있거나 지원하는 PNG 또는 EXR 형식이 아닙니다."),
    OUTPUT_CONFLICT(HttpStatus.CONFLICT, "이미 제출한 결과와 다른 파일 또는 형식입니다.");

    private final HttpStatus status;
    private final String message;

    OutputErrorCode(HttpStatus status, String message) { this.status = status; this.message = message; }
    @Override public HttpStatus getStatus() { return status; }
    @Override public String getCode() { return name(); }
    @Override public String getMessage() { return message; }
}
