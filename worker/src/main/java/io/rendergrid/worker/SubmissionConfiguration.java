package io.rendergrid.worker;

import java.time.Duration;
import java.util.Map;

/** 측정 최적값이 아닌 설정 가능한 초기 제출·보관 정책이다. */
record SubmissionConfiguration(SubmissionRetry.Policy retryPolicy, long retentionPressureBytes) {
    static SubmissionConfiguration fromEnvironment(Map<String, String> env) {
        long maxAttempts = positive(env, "WORKER_SUBMISSION_MAX_ATTEMPTS", 10);
        if (maxAttempts > Integer.MAX_VALUE) throw new IllegalArgumentException("WORKER_SUBMISSION_MAX_ATTEMPTS는 2147483647 이하여야 합니다.");
        return new SubmissionConfiguration(new SubmissionRetry.Policy(
                (int) maxAttempts,
                Duration.ofSeconds(positive(env, "WORKER_SUBMISSION_MAX_SECONDS", 300)),
                Duration.ofMillis(positive(env, "WORKER_SUBMISSION_INITIAL_DELAY_MILLIS", 1000)),
                Duration.ofMillis(positive(env, "WORKER_SUBMISSION_MAX_DELAY_MILLIS", 30000)), 0.2),
                positive(env, "WORKER_RESULT_PRESSURE_BYTES", 10L * 1024 * 1024 * 1024));
    }

    private static long positive(Map<String, String> env, String key, long fallback) {
        try {
            long value = Long.parseLong(env.getOrDefault(key, Long.toString(fallback)));
            if (value < 1) throw new IllegalArgumentException(key + "는 양수여야 합니다.");
            return value;
        } catch (NumberFormatException failure) { throw new IllegalArgumentException(key + "는 양의 정수여야 합니다.", failure); }
    }
}
