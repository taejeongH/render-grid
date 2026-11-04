package io.rendergrid.server.domain.task.service;

import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/** 렌더 실패와 Lease 만료가 같은 재시도 간격을 사용한다. */
public final class TaskRetryPolicy {
    private TaskRetryPolicy() {}

    public static Instant availableAt(int retryCount, Instant now) {
        long baseMillis = 10_000L << Math.min(retryCount, 2);
        return now.plusMillis(baseMillis + ThreadLocalRandom.current().nextLong(baseMillis / 5 + 1));
    }
}
