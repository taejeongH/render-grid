package io.rendergrid.server.domain.job.entity;

public enum JobStatus {
    PENDING, RUNNING, COMPLETED, PARTIALLY_COMPLETED, FAILED, CANCELLING, CANCELLED
}
