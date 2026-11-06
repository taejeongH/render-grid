package io.rendergrid.server.domain.job.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum JobErrorCode implements ErrorCode {
    JOB_EXECUTION_STOP_PENDING(HttpStatus.CONFLICT, "실행 중단이 아직 확인되지 않아 Job을 삭제할 수 없습니다."),
    JOB_DELETE_NOT_ALLOWED(HttpStatus.CONFLICT, "실행이 종료된 Job만 삭제할 수 있습니다."),
    JOB_CANCEL_NOT_ALLOWED(HttpStatus.CONFLICT, "대기 또는 실행 중인 Job만 취소할 수 있습니다."),
    JOB_RETRY_NOT_ALLOWED(HttpStatus.CONFLICT, "최종 실패 Task가 있는 실패 또는 부분 완료 Job만 재실행할 수 있습니다."),
    JOB_NOT_FOUND(HttpStatus.NOT_FOUND, "Job을 찾을 수 없습니다."),
    JOB_SCENE_NOT_FOUND(HttpStatus.UNPROCESSABLE_ENTITY, "선택한 파일에 해당 Scene이 없습니다."),
    JOB_FRAME_RANGE_INVALID(HttpStatus.UNPROCESSABLE_ENTITY, "프레임은 -1048574~1048574 범위이며 시작은 종료 이하여야 하고 최대 10000개까지 요청할 수 있습니다.");

    private final HttpStatus status;
    private final String message;
    JobErrorCode(HttpStatus status, String message) { this.status = status; this.message = message; }
    @Override public HttpStatus getStatus() { return status; }
    @Override public String getCode() { return name(); }
    @Override public String getMessage() { return message; }
}
