package io.rendergrid.server.domain.job.exception;

import io.rendergrid.server.common.exception.ErrorCode;
import org.springframework.http.HttpStatus;

public enum JobErrorCode implements ErrorCode {
    JOB_OUTPUT_PREFIX_INVALID(HttpStatus.UNPROCESSABLE_ENTITY, "출력 접두사는 영문·숫자·밑줄·하이픈 1~64자이며 Windows 예약명은 사용할 수 없습니다."),
    JOB_BATCH_SCENE_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_ENTITY, "한 요청에서 Scene을 1개 이상 10개 이하로 선택해야 합니다."),
    JOB_BATCH_TASK_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_ENTITY, "한 요청의 전체 Task는 최대 10000개까지 생성할 수 있습니다."),
    JOB_BATCH_DUPLICATE_SCENE(HttpStatus.UNPROCESSABLE_ENTITY, "한 요청에서 같은 Scene을 중복 선택할 수 없습니다."),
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
