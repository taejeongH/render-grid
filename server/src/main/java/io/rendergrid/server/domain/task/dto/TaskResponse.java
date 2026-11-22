package io.rendergrid.server.domain.task.dto;

import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskStatus;

public record TaskResponse(long id, int frameNumber, TaskStatus status, int executionRound, int retryCount, Long minimumRenderBudgetBytes) {
    public static TaskResponse from(Task task) {
        return new TaskResponse(task.getId(), task.getFrameNumber(), task.getStatus(), task.getExecutionRound(), task.getRetryCount(), task.getMinimumRenderBudgetBytes());
    }
}
