package io.rendergrid.server.domain.job.dto;

import io.rendergrid.server.domain.job.entity.JobStatus;

public record CreatedJobResponse(long jobId, JobStatus status, long totalTasks) {}
