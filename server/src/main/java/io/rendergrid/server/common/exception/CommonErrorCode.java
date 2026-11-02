package io.rendergrid.server.common.exception;

import org.springframework.http.HttpStatus;

public enum CommonErrorCode implements ErrorCode {
    INTERNAL_API_UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "내부 API 인증 정보가 유효하지 않습니다."),
    INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식과 입력값을 확인해 주세요."),
    UPLOAD_LIMIT_EXCEEDED(HttpStatus.PAYLOAD_TOO_LARGE, "파일 업로드 크기 제한을 초과했습니다."),
    INTERNAL_SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 내부 오류가 발생했습니다.");

    private final HttpStatus status;
    private final String message;

    CommonErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    @Override public HttpStatus getStatus() { return status; }
    @Override public String getCode() { return name(); }
    @Override public String getMessage() { return message; }
}
