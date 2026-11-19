package io.rendergrid.server.domain.worker;

import io.rendergrid.server.domain.worker.entity.Worker;
import io.rendergrid.server.domain.worker.entity.WorkerStatus;
import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorkerIdleSinceTest {
    @Test void keepsIdleOrderAcrossReportsAndResetsOnlyOnOccupyOfflineAndReturn() {
        Instant now = Instant.parse("2026-11-19T00:00:00Z");
        Worker worker = new Worker("worker", WorkerStatus.IDLE, 2, null, null, now);
        assertNull(worker.getIdleSince());
        worker.recordHeartbeat(1, null, null, false, now);
        worker.recordHeartbeat(1, null, null, false, now.plusSeconds(10));
        assertEquals(now, worker.getIdleSince());
        worker.occupySlot();
        assertNull(worker.getIdleSince());
        worker.recordHeartbeat(1, null, null, true, now.plusSeconds(20));
        assertNull(worker.getIdleSince());
        worker.recordHeartbeat(1, null, null, false, now.plusSeconds(30));
        assertEquals(now.plusSeconds(30), worker.getIdleSince());
        worker.markOffline();
        assertNull(worker.getIdleSince());
        worker.recordHeartbeat(1, null, null, false, now.plusSeconds(40));
        assertEquals(now.plusSeconds(40), worker.getIdleSince());
    }
}
