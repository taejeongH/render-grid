package io.rendergrid.worker;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SubmissionConfigurationTest {
    @Test void defaultsMatchApprovedInitialPolicyAndCanBeOverridden() {
        assertTrue(SubmissionConfiguration.fromEnvironment(Map.of("WORKER_S3_DIRECT_TEST_ENABLED","true")).s3DirectTestEnabled());
        assertThrows(IllegalArgumentException.class,()->SubmissionConfiguration.fromEnvironment(Map.of("WORKER_S3_DIRECT_TEST_ENABLED","yes")));
        var defaults = SubmissionConfiguration.fromEnvironment(Map.of());
        assertFalse(defaults.s3DirectTestEnabled());
        assertEquals(10, defaults.retryPolicy().maxAttempts());
        assertEquals(Duration.ofMinutes(5), defaults.retryPolicy().maxElapsed());
        assertEquals(Duration.ofSeconds(1), defaults.retryPolicy().initialDelay());
        assertEquals(Duration.ofSeconds(30), defaults.retryPolicy().maxDelay());
        assertEquals(10737418240L, defaults.retentionPressureBytes());
        var changed = SubmissionConfiguration.fromEnvironment(Map.of("WORKER_SUBMISSION_MAX_ATTEMPTS", "5",
                "WORKER_RESULT_PRESSURE_BYTES", "1234"));
        assertEquals(5, changed.retryPolicy().maxAttempts());
        assertEquals(1234, changed.retentionPressureBytes());
    }

    @Test void invalidLimitsFailWithKoreanValidationBeforeWorkerStarts() {
        for (String value : new String[]{"0", "-1", "2147483648", "abc"}) {
            var failure = assertThrows(IllegalArgumentException.class, () -> SubmissionConfiguration.fromEnvironment(
                    Map.of("WORKER_SUBMISSION_MAX_ATTEMPTS", value)));
            assertTrue(failure.getMessage().contains("WORKER_SUBMISSION_MAX_ATTEMPTS"));
        }
        assertThrows(IllegalArgumentException.class, () -> SubmissionConfiguration.fromEnvironment(
                Map.of("WORKER_SUBMISSION_INITIAL_DELAY_MILLIS", "31000")));
        assertThrows(IllegalArgumentException.class, () -> SubmissionConfiguration.fromEnvironment(
                Map.of("WORKER_SUBMISSION_MAX_SECONDS", "31536001")));
    }
}
