package io.rendergrid.worker;

import java.io.IOException;

/** HTTP 전송 실패를 로컬 파일·응답 검증 실패와 구분하고 원본 원인을 보존한다. */
final class WorkerTransportException extends IOException {
    WorkerTransportException(IOException cause) { super("Worker 내부 API 전송에 실패했습니다.", cause); }
}
