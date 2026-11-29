package io.rendergrid.server.domain.output.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum OutputErrorCode implements ErrorCode {
    OUTPUT_STORAGE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "이 저장소의 결과 다운로드와 미리보기는 아직 지원하지 않습니다."),
    OUTPUT_RANGE_UNSUPPORTED(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, "S3 결과의 부분 범위 요청은 지원하지 않습니다."),
    RESULT_TRANSFER_DISABLED(HttpStatus.SERVICE_UNAVAILABLE, "TEST S3 업로드 허가가 활성화되지 않았습니다."),
    RESULT_TRANSFER_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "S3 업로드 허가에 필요한 저장소 상태를 확인할 수 없습니다."),
    RESULT_RECOVERY_TARGET_REMOVED(HttpStatus.NOT_FOUND, "과거 실행과 Task가 삭제되어 결과 처분을 확인할 수 없습니다."),
    RESULT_INPUT_MISMATCH(HttpStatus.CONFLICT, "보관 결과의 입력 정보가 현재 실행 입력과 일치하지 않습니다."),
    OUTPUT_NOT_FOUND(HttpStatus.NOT_FOUND, "확정된 결과물이 없습니다."),
    OUTPUT_PREVIEW_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "EXR 미리보기를 생성하지 못했습니다. 원본 다운로드를 이용해 주세요."),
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
