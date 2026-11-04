package io.rendergrid.server.common.web;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;

public final class WorkerIdParser {
    private WorkerIdParser() {}

    /**
     * 실행 소유권 API의 Worker 헤더가 양의 long 정수인지 공통으로 검사한다.
     */
    public static long parse(String workerId) {
        if (!workerId.matches("[0-9]+")) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        long parsedWorkerId;
        try {
            parsedWorkerId = Long.parseLong(workerId);
        } catch (NumberFormatException failure) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        if (parsedWorkerId < 1) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        return parsedWorkerId;
    }
}
