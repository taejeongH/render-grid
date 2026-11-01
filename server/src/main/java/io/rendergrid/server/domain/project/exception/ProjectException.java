package io.rendergrid.server.domain.project.exception;

import org.springframework.http.HttpStatus;

public class ProjectException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public ProjectException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public ProjectException(HttpStatus status, String code, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }

    public static ProjectException invalid(String message) {
        return new ProjectException(HttpStatus.UNPROCESSABLE_ENTITY, "PROJECT_INVALID", message);
    }

    public static ProjectException limit() {
        return new ProjectException(HttpStatus.PAYLOAD_TOO_LARGE, "PROJECT_LIMIT_EXCEEDED",
                "프로젝트의 업로드 크기, 압축 해제 크기 또는 항목 수 제한을 초과했습니다.");
    }
}
