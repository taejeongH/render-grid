package io.rendergrid.server.common.web;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;

public final class WorkerIdParser {
    private WorkerIdParser() {}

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
