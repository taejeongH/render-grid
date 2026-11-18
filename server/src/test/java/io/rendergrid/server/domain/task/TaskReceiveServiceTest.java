package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.domain.task.service.TaskReceiveEligibilityService;
import io.rendergrid.server.domain.task.service.TaskReceiveService;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskReceiveServiceTest {
    @Test void disabledTransportDoesNotTouchDatabase() {
        var eligibility = mock(TaskReceiveEligibilityService.class);
        var service = new TaskReceiveService(eligibility, false, Duration.ofSeconds(30));
        var failure = assertThrows(BusinessException.class, () -> service.receive(1, UUID.randomUUID()));
        assertEquals("TASK_RECEIVE_DISABLED", failure.getErrorCode().getCode());
        verifyNoInteractions(eligibility);
    }

    @Test void deliveryBeforeRegistrationOrAfterShutdownDoesNotInventAnAssignment() {
        var service = new TaskReceiveService(mock(TaskReceiveEligibilityService.class), true, Duration.ofSeconds(30));
        UUID id = UUID.randomUUID();
        var offer = new ReceiveTaskResponse(1, 2, Instant.now(), 3, "scene.blend", "Scene", 1, "CYCLES", "CPU", "a".repeat(64), 1);
        assertFalse(service.deliver(1, id, offer));
        var result = service.receive(1, id);
        service.destroy();
        assertEquals(204, ((ResponseEntity<?>) result.getResult()).getStatusCode().value());
        assertFalse(service.deliver(1, id, offer));
        assertThrows(BusinessException.class, () -> service.receive(1, UUID.randomUUID()));
    }

    @Test void timeoutValidationRejectsZeroAndExcessiveDurations() {
        for (Duration timeout : new Duration[]{Duration.ZERO, Duration.ofMinutes(6)}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new TaskReceiveService(mock(TaskReceiveEligibilityService.class), true, timeout));
        }
    }
}
