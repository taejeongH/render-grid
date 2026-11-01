package io.rendergrid.server.persistence;

public enum JobStatus {
    PENDING, RUNNING, COMPLETED, PARTIALLY_COMPLETED, FAILED, CANCELLING, CANCELLED
}
