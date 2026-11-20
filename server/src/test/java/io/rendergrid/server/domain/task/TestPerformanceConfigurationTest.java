package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.TestPerformanceConfiguration;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;

class TestPerformanceConfigurationTest {
    @Test void requestOrderRequiresTestProfileAndCentralReceiveEnabled() {
        var properties = new SchedulingProperties(SchedulingProperties.Mode.CENTRAL_LONG_POLL, Duration.ofSeconds(1), 64,
                SchedulingProperties.WorkerSelection.RECEIVE_ORDER);
        var environment = new MockEnvironment().withProperty("rendergrid.worker.test-long-poll-enabled", "true");
        assertThrows(IllegalArgumentException.class, () -> new TestPerformanceConfiguration(properties, environment));
        environment.setActiveProfiles("test");
        assertDoesNotThrow(() -> new TestPerformanceConfiguration(properties, environment));
        environment.setProperty("rendergrid.worker.test-long-poll-enabled", "false");
        assertThrows(IllegalArgumentException.class, () -> new TestPerformanceConfiguration(properties, environment));
        environment.setProperty("rendergrid.worker.test-long-poll-enabled", "true");
        var pullWithReceiveOrder = new SchedulingProperties(SchedulingProperties.Mode.PULL, Duration.ofSeconds(1), 64,
                SchedulingProperties.WorkerSelection.RECEIVE_ORDER);
        assertThrows(IllegalArgumentException.class, () -> new TestPerformanceConfiguration(pullWithReceiveOrder, environment));
        assertEquals(SchedulingProperties.WorkerSelection.FASTEST,
                new SchedulingProperties(SchedulingProperties.Mode.PULL, Duration.ofSeconds(1), 64).workerSelection());
    }
}
