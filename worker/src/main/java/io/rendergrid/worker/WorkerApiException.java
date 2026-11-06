package io.rendergrid.worker;

import java.io.IOException;

/** 내부 API의 영구 거부와 재시도 가능한 전송 오류를 구분한다. */
public final class WorkerApiException extends IOException {
    private final int statusCode;

    public WorkerApiException(int statusCode) {
        super("Worker 내부 API 요청이 실패했습니다. HTTP 상태: " + statusCode);
        this.statusCode = statusCode;
    }

    public int statusCode() { return statusCode; }

    public boolean isRetryable() {
        return statusCode == 408 || statusCode == 429 || statusCode >= 500 && statusCode <= 599;
    }
}
