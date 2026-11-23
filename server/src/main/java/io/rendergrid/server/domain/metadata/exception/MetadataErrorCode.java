package io.rendergrid.server.domain.metadata.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum MetadataErrorCode implements ErrorCode {
    METADATA_NOT_READY(HttpStatus.CONFLICT, "사용 가능한 분석 결과가 없습니다. 분석 상태를 확인해 주세요."),
    METADATA_ANALYSIS_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "메타데이터 분석에 실패했습니다. 서버 로그를 확인하거나 다시 분석해 주세요."),
    METADATA_INVALID_BLEND(HttpStatus.UNPROCESSABLE_ENTITY, "선택한 파일을 Blender 프로젝트로 분석할 수 없습니다."),
    METADATA_ANALYSIS_TIMEOUT(HttpStatus.SERVICE_UNAVAILABLE, "프로젝트 분석 제한 시간을 초과했습니다. 잠시 후 다시 시도해 주세요.");

    private final HttpStatus status;
    private final String message;

    MetadataErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    @Override public HttpStatus getStatus() { return status; }
    @Override public String getCode() { return name(); }
    @Override public String getMessage() { return message; }
}
