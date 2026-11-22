package io.rendergrid.worker;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkerMemoryConfigurationTest {
    @Test void isolationRequiresExplicitBudgetsAndDefaultsToDisabled() {
        assertNull(WorkerMemoryConfiguration.fromEnvironment(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> WorkerMemoryConfiguration.fromEnvironment(Map.of("WORKER_MEMORY_ISOLATION", "CGROUP_V2")));
        var memory = WorkerMemoryConfiguration.fromEnvironment(Map.of("WORKER_MEMORY_ISOLATION", "CGROUP_V2",
                "WORKER_CGROUP_ROOT", Path.of(".").toAbsolutePath().toString(), "BLENDER_MEMORY_LIMIT_BYTES", "1024",
                "WORKER_MEMORY_RESERVE_BYTES", "512"));
        assertEquals(1024, memory.renderLimitBytes());
        assertEquals(512, memory.reserveBytes());
        assertThrows(IllegalArgumentException.class, () -> new WorkerMemoryConfiguration(Path.of("relative"), 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new WorkerMemoryConfiguration(Path.of(".").toAbsolutePath(), Long.MAX_VALUE - 1, 3));
    }

    @Test void plainKillOrAncestorOomIsNotLocalLimitEvidence() {
        assertFalse(new MemoryUsage(1024, 500, 0, 1).limitExceeded());
        assertFalse(new MemoryUsage(1024, 500, 1, 0).limitExceeded());
        assertTrue(new MemoryUsage(1024, 1100, 1, 1).limitExceeded());
    }
}
