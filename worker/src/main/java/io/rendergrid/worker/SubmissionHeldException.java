package io.rendergrid.worker;

import java.io.IOException;

/** 실제 종료한 과거 대상의 삭제를 확인해 파일을 보류했음을 실행 슬롯에 전달한다. */
final class SubmissionHeldException extends IOException {
    SubmissionHeldException(WorkerApiException cause) {
        super("삭제된 과거 실행의 로컬 파일을 보류했습니다. 보관 압력 기준 안에서 새 작업을 받을 수 있습니다.", cause);
    }
}
