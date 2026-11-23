package io.rendergrid.server.domain.project.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum ProjectErrorCode implements ErrorCode {
    PROJECT_FILENAME_REQUIRED(HttpStatus.UNPROCESSABLE_ENTITY, "업로드 파일 이름이 필요합니다."),
    PROJECT_INVALID_FILENAME(HttpStatus.UNPROCESSABLE_ENTITY, "255자 이하의 .zip 파일 이름을 사용해야 합니다."),
    PROJECT_INVALID_ARCHIVE(HttpStatus.UNPROCESSABLE_ENTITY, "비어 있지 않은 올바른 ZIP 파일을 업로드해야 합니다."),
    PROJECT_UNSUPPORTED_ARCHIVE_ENTRY(HttpStatus.UNPROCESSABLE_ENTITY,
            "ZIP의 링크, 특수 파일, 암호화 또는 지원하지 않는 압축 항목은 허용하지 않습니다."),
    PROJECT_INVALID_ARCHIVE_PATH(HttpStatus.UNPROCESSABLE_ENTITY, "ZIP에는 허용된 이름의 상대 경로만 사용할 수 있습니다."),
    PROJECT_ARCHIVE_PATH_CONFLICT(HttpStatus.UNPROCESSABLE_ENTITY, "ZIP에 중복되거나 충돌하는 파일 경로가 포함되어 있습니다."),
    PROJECT_BLEND_FILE_NOT_FOUND(HttpStatus.UNPROCESSABLE_ENTITY, "프로젝트에 .blend 파일이 하나 이상 있어야 합니다."),
    PROJECT_LIMIT_EXCEEDED(HttpStatus.PAYLOAD_TOO_LARGE,
            "프로젝트의 업로드 크기, 압축 해제 크기 또는 항목 수 제한을 초과했습니다."),
    PROJECT_DELETING(HttpStatus.CONFLICT, "삭제 중인 프로젝트는 사용할 수 없습니다."),
    PROJECT_NOT_FOUND(HttpStatus.NOT_FOUND, "프로젝트를 찾을 수 없습니다."),
    PROJECT_BLEND_SELECTION_INVALID(HttpStatus.UNPROCESSABLE_ENTITY, "프로젝트에 포함된 .blend 파일의 상대 경로를 선택해야 합니다.");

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
