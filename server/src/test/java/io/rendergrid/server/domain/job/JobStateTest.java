package io.rendergrid.server.domain.job;

import io.rendergrid.server.domain.job.entity.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class JobStateTest {
    private static final Instant NOW = Instant.parse("2026-11-02T00:00:00Z");

    @Test
    void aggregatesEveryCombinationWithoutFinishingIncompleteJobs() {
        for (int pending = 0; pending <= 2; pending++)
            for (int running = 0; running <= 2; running++)
                for (int completed = 0; completed <= 2; completed++)
                    for (int failed = 0; failed <= 2; failed++) {
                        TaskCounts counts = new TaskCounts(pending, running, completed, failed, 0);
                        if (counts.total() == 0) continue;
                        JobStatus expected = pending + running > 0 ? JobStatus.RUNNING
                                : failed == 0 ? JobStatus.COMPLETED : completed == 0 ? JobStatus.FAILED : JobStatus.PARTIALLY_COMPLETED;
                        assertEquals(expected, counts.aggregate(JobStatus.RUNNING), counts.toString());
                        assertEquals(completed * 100.0 / counts.total(), counts.progressPercent());
                    }
    }

    @Test
    void keepsRunningWhileAllTasksWaitForAutomaticRetry() {
        TaskCounts counts = new TaskCounts(2, 0, 0, 0, 0);
        assertEquals(JobStatus.PENDING, counts.aggregate(JobStatus.PENDING));
        assertEquals(JobStatus.RUNNING, counts.aggregate(JobStatus.RUNNING));
        assertEquals(JobStatus.RUNNING, counts.aggregate(JobStatus.FAILED));
    }

    @Test
    void cancellationWaitsForAllTasksAndPreservesSuccessfulProgress() {
        assertEquals(JobStatus.CANCELLING, new TaskCounts(0, 1, 1, 0, 1).aggregate(JobStatus.CANCELLING));
        TaskCounts counts = new TaskCounts(0, 0, 1, 1, 2);
        assertEquals(JobStatus.CANCELLED, counts.aggregate(JobStatus.CANCELLING));
        assertEquals(25.0, counts.progressPercent());
        assertThrows(IllegalStateException.class, () -> counts.aggregate(JobStatus.RUNNING));
    }

    @Test
    void maintainsTimestampsAcrossRepeatedAggregationAndManualRetry() {
        Job job = job(JobStatus.PENDING);
        job.aggregateStatus(new TaskCounts(1, 1, 0, 0, 0), NOW);
        assertEquals(NOW, job.getStartedAt());
        assertNull(job.getFinishedAt());
        job.aggregateStatus(new TaskCounts(0, 0, 1, 1, 0), NOW.plusSeconds(1));
        assertEquals(JobStatus.PARTIALLY_COMPLETED, job.getStatus());
        job.aggregateStatus(new TaskCounts(0, 0, 1, 1, 0), NOW.plusSeconds(2));
        assertEquals(NOW.plusSeconds(1), job.getFinishedAt());
        job.aggregateStatus(new TaskCounts(1, 0, 1, 0, 0), NOW.plusSeconds(3));
        assertEquals(NOW, job.getStartedAt());
        assertNull(job.getFinishedAt());
        job.aggregateStatus(new TaskCounts(0, 0, 2, 0, 0), NOW.plusSeconds(4));
        assertEquals(JobStatus.COMPLETED, job.getStatus());
        assertThrows(IllegalStateException.class, () -> job.aggregateStatus(new TaskCounts(1, 0, 1, 0, 0), NOW));
    }

    @Test
    void rejectsEmptyJobsAndInvalidTransitions() {
        assertThrows(IllegalStateException.class, () -> new TaskCounts(0, 0, 0, 0, 0).aggregate(JobStatus.PENDING));
        assertThrows(IllegalArgumentException.class, () -> new TaskCounts(-1, 0, 0, 0, 0));
        assertThrows(IllegalStateException.class, () -> job(JobStatus.PENDING).aggregateStatus(new TaskCounts(0, 0, 2, 0, 0), NOW));
        assertEquals(0.0, new TaskCounts(0, 0, 0, 0, 0).progressPercent());
    }

    @Test
    void cancellationPolicyAndTransitionCoverEveryJobStatus() {
        for (JobStatus initialStatus : JobStatus.values()) {
            Job job = job(initialStatus);
            boolean cancellationAllowed = switch (initialStatus) {
                case PENDING, RUNNING -> true;
                case COMPLETED, PARTIALLY_COMPLETED, FAILED, CANCELLING, CANCELLED -> false;
            };
            assertEquals(cancellationAllowed, job.canBeginCancellation(), initialStatus.name());
            assertEquals(initialStatus, job.getStatus());
            if (cancellationAllowed) {
                job.requestCancellation();
                assertEquals(JobStatus.CANCELLING, job.getStatus());
                assertFalse(job.canBeginCancellation());
            } else {
                IllegalStateException exception = assertThrows(IllegalStateException.class, job::requestCancellation);
                assertEquals("대기 또는 실행 중인 Job만 취소를 시작할 수 있습니다.", exception.getMessage());
                assertEquals(initialStatus, job.getStatus());
            }
            assertEquals(NOW, job.getCreatedAt());
            assertNull(job.getStartedAt());
            assertNull(job.getFinishedAt());
        }
    }

    private Job job(JobStatus status) { return new Job(1L, "main.blend", "Scene", 1, 2, status, NOW, null, null); }
}
