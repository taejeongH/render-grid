package io.rendergrid.worker;

import java.io.IOException;

/** 내부 API의 영구 거부와 재시도 가능한 전송 오류를 구분한다. */
public final class WorkerApiException extends IOException {
    private final int statusCode;
    private final String errorCode;

    public WorkerApiException(int statusCode) {
        this(statusCode, null);
    }

    public WorkerApiException(int statusCode, String errorCode) {
        super("Worker 내부 API 요청이 실패했습니다. HTTP 상태: " + statusCode);
        this.statusCode = statusCode;
        this.errorCode = errorCode;
    }

    public int statusCode() { return statusCode; }
    public String errorCode() { return errorCode; }

    public boolean isRetryable() {
        return statusCode == 408 || statusCode == 429 || statusCode >= 500 && statusCode <= 599;
    }
}
