package io.rendergrid.worker;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SubmissionRetryTest {
    private final AtomicLong now = new AtomicLong();
    private final List<Duration> waits = new ArrayList<>();

    private SubmissionRetry retry(int attempts, Duration elapsed) {
        return new SubmissionRetry(new SubmissionRetry.Policy(attempts, elapsed, Duration.ofSeconds(1),
                Duration.ofSeconds(3), 0.2), now::get, () -> 0.5, delay -> {
                    waits.add(delay);
                    now.addAndGet(delay.toNanos());
                });
    }

    @Test void transientFailuresRetryTheSameOperationWithBoundedBackoffAndJitter() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        retry(5, Duration.ofMinutes(1)).run(() -> {
            int call = calls.incrementAndGet();
            if (call < 4) throw new WorkerApiException(call == 1 ? 503 : 429);
        }, () -> false);
        assertEquals(4, calls.get());
        assertEquals(List.of(Duration.ofMillis(1100), Duration.ofMillis(2200), Duration.ofSeconds(3)), waits);
    }

    @Test void ownershipCancellationAuthenticationAndInvalidInputDoNotRetry() {
        for (int status : List.of(400, 401, 403, 404, 409, 413, 422)) {
            AtomicInteger calls = new AtomicInteger();
            WorkerApiException failure = assertThrows(WorkerApiException.class, () ->
                    retry(10, Duration.ofMinutes(1)).run(() -> {
                        calls.incrementAndGet();
                        throw new WorkerApiException(status);
                    }, () -> false));
            assertEquals(status, failure.statusCode());
            assertEquals(1, calls.get());
        }
        assertTrue(waits.isEmpty());
    }

    @Test void exhaustedAttemptsPreserveTheOriginalTransportFailures() {
        AtomicInteger calls = new AtomicInteger();
        IOException failure = assertThrows(IOException.class, () -> retry(3, Duration.ofMinutes(1)).run(() -> {
            calls.incrementAndGet();
            throw new WorkerTransportException(new IOException("통신 단절"));
        }, () -> false));
        assertEquals(3, calls.get());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals(1, failure.getSuppressed()[0].getSuppressed().length);
    }

    @Test void elapsedBudgetIncludesRequestTimeAndDoesNotStartAnotherAttempt() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(IOException.class, () -> retry(10, Duration.ofSeconds(5)).run(() -> {
            calls.incrementAndGet();
            now.addAndGet(Duration.ofSeconds(4).toNanos());
            throw new WorkerTransportException(new IOException("응답 시간 초과"));
        }, () -> false));
        assertEquals(1, calls.get());
        assertTrue(waits.isEmpty());
    }

    @Test void cancellationDuringBackoffPreventsResubmission() {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger calls = new AtomicInteger();
        SubmissionRetry retry = new SubmissionRetry(new SubmissionRetry.Policy(10, Duration.ofMinutes(1),
                Duration.ofSeconds(1), Duration.ofSeconds(3), 0.2), now::get, () -> 0,
                delay -> cancelled.set(true));
        assertThrows(InterruptedException.class, () -> retry.run(() -> {
            calls.incrementAndGet();
            throw new WorkerTransportException(new IOException("통신 단절"));
        }, cancelled::get));
        assertEquals(1, calls.get());
    }

    @Test void interruptedRequestIsNotRetried() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(InterruptedException.class, () -> retry(10, Duration.ofMinutes(1)).run(() -> {
            calls.incrementAndGet();
            throw new InterruptedException("종료 요청");
        }, () -> false));
        assertEquals(1, calls.get());
        assertTrue(waits.isEmpty());
    }
}
