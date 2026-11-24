package io.rendergrid.server.domain.job.dto;

import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.entity.TaskCounts;
import java.time.Instant;

public record JobResponse(long id, long projectId, String blendFile, String sceneName, int startFrame, int endFrame,
                          JobStatus status, Instant createdAt, Instant startedAt, Instant finishedAt,
                          long totalTasks, long completedTasks, long failedTasks, long runningTasks,
                          long pendingTasks, long cancelledTasks, double progressPercent, String outputPrefix) {
    public static JobResponse from(Job job, TaskCounts taskCounts) {
        return new JobResponse(job.getId(), job.getProjectId(), job.getBlendFilePath(), job.getSceneName(),
                job.getStartFrame(), job.getEndFrame(), job.getStatus(), job.getCreatedAt(), job.getStartedAt(), job.getFinishedAt(),
                taskCounts.total(), taskCounts.completed(), taskCounts.failed(), taskCounts.running(),
                taskCounts.pending(), taskCounts.cancelled(), taskCounts.progressPercent(), job.getOutputPrefix());
    }
}
