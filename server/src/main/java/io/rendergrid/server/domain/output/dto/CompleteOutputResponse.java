package io.rendergrid.server.domain.output.dto;

import io.rendergrid.server.domain.task.entity.TaskStatus;

public record CompleteOutputResponse(long taskId, TaskStatus status) {}
