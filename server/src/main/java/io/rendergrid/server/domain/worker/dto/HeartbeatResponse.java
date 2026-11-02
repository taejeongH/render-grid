package io.rendergrid.server.domain.worker.dto;

import java.time.Instant;
import java.util.List;

public record HeartbeatResponse(List<RenewedLease> renewedLeases, List<Long> rejectedAttemptIds, List<Long> cancelAttemptIds) {
    public record RenewedLease(long attemptId, Instant leaseExpiresAt) {}
}
