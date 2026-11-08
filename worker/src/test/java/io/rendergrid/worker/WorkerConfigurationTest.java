package io.rendergrid.worker;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerConfigurationTest {
    @TempDir Path directory;

    @Test
    void claimIntervalIsIndependentAndSupportsSubsecondCandidates() {
        var env = new HashMap<>(Map.of("WORKER_NAME", "one", "WORKER_WORK_DIRECTORY", directory.toString(),
                "INTERNAL_API_TOKEN", "test-token", "WORKER_HEARTBEAT_INTERVAL_SECONDS", "20"));
        var defaultConfiguration = WorkerConfiguration.fromEnvironment(env);
        assertEquals(Duration.ofSeconds(2), defaultConfiguration.claimInterval());
        assertEquals(Duration.ofSeconds(20), defaultConfiguration.heartbeatInterval());
        var directConfiguration = new WorkerConfiguration(defaultConfiguration.name(), defaultConfiguration.serverUrl(),
                defaultConfiguration.workDirectory(), defaultConfiguration.blenderExecutable(), defaultConfiguration.apiToken(),
                defaultConfiguration.heartbeatInterval());
        assertEquals(Duration.ofSeconds(2), directConfiguration.claimInterval());
        for (String value : new String[]{"10000", "2000", "1000", "500"}) {
            env.put("WORKER_CLAIM_INTERVAL_MILLIS", value);
            var configuration = WorkerConfiguration.fromEnvironment(env);
            assertEquals(Long.parseLong(value), configuration.claimInterval().toMillis());
            assertEquals(20, configuration.heartbeatInterval().toSeconds());
        }
        for (String value : new String[]{"0", "-1", "1.5", "31536000001", "9223372036854775808"}) {
            env.put("WORKER_CLAIM_INTERVAL_MILLIS", value);
            assertThrows(IllegalArgumentException.class, () -> WorkerConfiguration.fromEnvironment(env));
        }
    }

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
