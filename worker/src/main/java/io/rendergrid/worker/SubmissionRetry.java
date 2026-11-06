package io.rendergrid.worker;

import java.io.IOException;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/** 렌더 재시도 예산과 독립적으로 같은 파일의 제출만 제한된 시간 동안 재시도한다. */
final class SubmissionRetry {
    static final class LimitExceededException extends IOException {
        LimitExceededException() { super("제출 복구 라운드의 요청 횟수 또는 시간 상한에 도달했습니다."); }
    }
    record Policy(int maxAttempts, Duration maxElapsed, Duration initialDelay, Duration maxDelay,
                  double jitterFraction) {
        Policy {
            if (maxAttempts < 1 || !validDuration(maxElapsed) || !validDuration(initialDelay)
                    || !validDuration(maxDelay) || initialDelay.compareTo(maxDelay) > 0
                    || !Double.isFinite(jitterFraction) || jitterFraction < 0 || jitterFraction > 1) {
                throw new IllegalArgumentException("제출 재시도 횟수·기간·간격·jitter 설정이 유효하지 않습니다.");
            }
        }

        private static boolean validDuration(Duration duration) {
            return duration != null && duration.compareTo(Duration.ofMillis(1)) >= 0
                    && duration.compareTo(Duration.ofDays(365)) <= 0;
        }
    }

    @FunctionalInterface interface Operation { void run() throws IOException, InterruptedException; }
    @FunctionalInterface interface Sleeper { void sleep(Duration delay) throws InterruptedException; }

    private final Policy policy;
    private final LongSupplier nanoTime;
    private final DoubleSupplier random;
    private final Sleeper sleeper;

    SubmissionRetry(Policy policy, LongSupplier nanoTime, DoubleSupplier random, Sleeper sleeper) {
        this.policy = policy;
        this.nanoTime = nanoTime;
        this.random = random;
        this.sleeper = sleeper;
    }

    /** 취소·영구 거부는 즉시 끝내고 소진 시 마지막 오류와 이전 실패를 함께 보존한다. */
    void run(Operation operation, BooleanSupplier cancelled) throws IOException, InterruptedException {
        long started = nanoTime.getAsLong();
        IOException previousFailure = null;
        long delayNanos = policy.initialDelay().toNanos();
        for (int attempt = 1; ; attempt++) {
            checkCancellation(cancelled);
            try {
                operation.run();
                return;
            } catch (IOException failure) {
                if (previousFailure != null) failure.addSuppressed(previousFailure);
                if (failure instanceof WorkerApiException apiFailure && !apiFailure.isRetryable()) throw failure;
                if (failure instanceof LimitExceededException) throw failure;
                if (!(failure instanceof WorkerApiException) && !(failure instanceof WorkerTransportException)) throw failure;
                previousFailure = failure;
                long remaining = policy.maxElapsed().toNanos() - (nanoTime.getAsLong() - started);
                if (attempt >= policy.maxAttempts() || remaining <= 0) throw failure;
                double sample = random.getAsDouble();
                if (!Double.isFinite(sample) || sample < 0 || sample >= 1) {
                    throw new IllegalStateException("제출 재시도 난수는 0 이상 1 미만이어야 합니다.", failure);
                }
                // 상한은 jitter를 포함한 실제 대기 간격에도 적용한다.
                long waitNanos = Math.min(policy.maxDelay().toNanos(),
                        delayNanos + (long) (delayNanos * policy.jitterFraction() * sample));
                if (waitNanos >= remaining) throw failure;
                checkCancellation(cancelled);
                sleeper.sleep(Duration.ofNanos(waitNanos));
                checkCancellation(cancelled);
                if (nanoTime.getAsLong() - started >= policy.maxElapsed().toNanos()) throw failure;
                delayNanos = Math.min(policy.maxDelay().toNanos(), delayNanos * 2);
            }
        }
    }

    private void checkCancellation(BooleanSupplier cancelled) throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) {
            throw new InterruptedException("결과 제출이 중단되었습니다.");
        }
    }
}
