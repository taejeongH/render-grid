package io.rendergrid.worker;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerConfigurationTest {
    @TempDir Path directory;

    @Test
    void requiresExplicitWorkerIdentityAndWorkspace() {
        assertThrows(IllegalArgumentException.class, () -> WorkerConfiguration.fromEnvironment(Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> WorkerConfiguration.fromEnvironment(Map.of("WORKER_NAME", "one")));
    }

    @Test
    void readsExternalSettingsAndRejectsInvalidServerOrigin() {
        var env = new HashMap<>(Map.of("WORKER_NAME", "one", "WORKER_WORK_DIRECTORY", directory.toString(),
                "SERVER_URL", "http://localhost:8090", "BLENDER_EXECUTABLE", "custom-blender", "INTERNAL_API_TOKEN", "test-token"));
        var config = WorkerConfiguration.fromEnvironment(env);
        assertEquals("custom-blender", config.blenderExecutable());
        assertEquals(8090, config.serverUrl().getPort());
        for (String invalid : new String[]{"file:///tmp/server", "http://user:pass@localhost", "http://localhost/api"}) {
            env.put("SERVER_URL", invalid);
            assertThrows(IllegalArgumentException.class, () -> WorkerConfiguration.fromEnvironment(env));
        }
    }

    @Test
    void preventsConcurrentWorkspaceReuseAndReleasesLock() throws Exception {
        try (var first = new WorkerWorkspace(directory)) {
            assertThrows(Exception.class, () -> new WorkerWorkspace(directory));
            try (var independent = new WorkerWorkspace(directory.resolve("second"))) {
                assertNotNull(independent);
            }
        }
        try (var restarted = new WorkerWorkspace(directory)) {
            assertNotNull(restarted);
        }
    }
}
