package io.rendergrid.server.domain.task.dto;

import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import java.time.Instant;

public record AttemptResponse(long id, long workerId, int executionRound, int attemptNumber,
                              AttemptStatus status, Instant assignedAt, Instant startedAt, Instant finishedAt,
                              Long executionDurationMillis, Integer processExitCode, String failureReason, String errorMessage,
                              Instant stopRequestedAt, Instant stopConfirmedAt, String stopReason, Instant executionStoppedAt, MemoryUsage memoryUsage) {
    public static AttemptResponse from(TaskAttempt attempt) {
        return new AttemptResponse(attempt.getId(), attempt.getWorkerId(), attempt.getExecutionRound(),
                attempt.getAttemptNumber(), attempt.getStatus(), attempt.getAssignedAt(), attempt.getStartedAt(),
                attempt.getFinishedAt(), attempt.getExecutionDurationMillis(), attempt.getProcessExitCode(),
                attempt.getFailureReason(), attempt.getErrorMessage(), attempt.getStopRequestedAt(),
                attempt.getStopConfirmedAt(), attempt.getStopReason(), attempt.getExecutionStoppedAt(), MemoryUsage.from(attempt));
    }
}
