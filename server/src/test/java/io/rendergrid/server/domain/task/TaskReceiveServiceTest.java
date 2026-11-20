package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.domain.task.service.TaskReceiveEligibilityService;
import io.rendergrid.server.domain.task.service.TaskReceiveService;
import io.rendergrid.server.domain.task.service.TaskDeliveryService;
import java.time.Duration;
import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.SchedulingProperties.Mode;
import org.springframework.context.ApplicationEventPublisher;
import java.time.Instant;
import java.util.UUID;
import java.util.Optional;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TaskReceiveServiceTest {
    @Test void aSecondRequestCannotOvertakeBetweenSequenceAllocationAndMapPublication() throws Exception {
        var service = new TaskReceiveService(mock(TaskReceiveEligibilityService.class), true, Duration.ofSeconds(30), properties(), mock(ApplicationEventPublisher.class), mock(TaskDeliveryService.class));
        CountDownLatch beforePublication = new CountDownLatch(1), publish = new CountDownLatch(1);
        var waitingMap = new ConcurrentHashMap<Long, Object>() {
            @Override public Object putIfAbsent(Long key, Object value) {
                if (key == 1L) {
                    beforePublication.countDown();
                    try { assertTrue(publish.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException("등록 재개가 중단됐습니다.", failure); }
                }
                return super.putIfAbsent(key, value);
            }
        };
        ReflectionTestUtils.setField(service, "waitingRequests", waitingMap);
        AtomicReference<Thread> secondThread = new AtomicReference<>();
        CountDownLatch secondStarted = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> service.receive(1, UUID.randomUUID()));
            try {
                assertTrue(beforePublication.await(3, TimeUnit.SECONDS));
                var second = executor.submit(() -> {
                    secondThread.set(Thread.currentThread()); secondStarted.countDown();
                    return service.receive(2, UUID.randomUUID());
                });
                assertTrue(secondStarted.await(3, TimeUnit.SECONDS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (secondThread.get().getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.onSpinWait();
                assertEquals(Thread.State.BLOCKED, secondThread.get().getState());
                assertEquals(1L, ReflectionTestUtils.getField(service, "registrationSequence"));
                assertTrue(waitingMap.isEmpty());
                publish.countDown();
                first.get(3, TimeUnit.SECONDS); second.get(3, TimeUnit.SECONDS);
                assertEquals(List.of(1L, 2L), new ArrayList<>(service.readyRequests().keySet()));
            } finally { publish.countDown(); }
        } finally { service.destroy(); }
    }

    @Test void sequenceIsAllocatedInsideRegistrationAndDelayedEligibilityKeepsItsOrder() throws Exception {
        var eligibility = mock(TaskReceiveEligibilityService.class);
        var service = new TaskReceiveService(eligibility, true, Duration.ofSeconds(30), properties(), mock(ApplicationEventPublisher.class), mock(TaskDeliveryService.class));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null; }).when(eligibility).requireReady(1);
        UUID first = UUID.randomUUID();
        Thread thread = new Thread(() -> service.receive(1, first));
        synchronized (service) {
            thread.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.onSpinWait();
            assertEquals(Thread.State.BLOCKED, thread.getState());
            assertEquals(0L, ReflectionTestUtils.getField(service, "registrationSequence"));
            assertTrue(service.readyRequests().isEmpty());
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            service.receive(2, UUID.randomUUID());
            // 준비되지 않은 앞 요청이 준비된 뒤 요청을 막지 않는다.
            assertEquals(List.of(2L), new ArrayList<>(service.readyRequests().keySet()));
            release.countDown();
            thread.join(3_000);
            assertFalse(thread.isAlive());
            assertEquals(List.of(1L, 2L), new ArrayList<>(service.readyRequests().keySet()));
            assertTrue(service.cancel(1, first));
            service.receive(1, UUID.randomUUID());
            assertEquals(List.of(2L, 1L), new ArrayList<>(service.readyRequests().keySet()));
        } finally { release.countDown(); thread.join(3_000); service.destroy(); }
    }

    private SchedulingProperties properties() { return new SchedulingProperties(Mode.CENTRAL_LONG_POLL, Duration.ofSeconds(1), 64); }
    private ReceiveTaskResponse offer() {
        return new ReceiveTaskResponse(1, 2, Instant.now(), 3, "scene.blend", "Scene", 1, "CYCLES", "CPU", "a".repeat(64), 1);
    }

    @Test void timeoutAndDeliverHaveOnlyOneWinnerAndOldCallbacksCannotRemoveNewWaiter() throws Exception {
        var service = new TaskReceiveService(mock(TaskReceiveEligibilityService.class), true, Duration.ofSeconds(30), properties(), mock(ApplicationEventPublisher.class), mock(TaskDeliveryService.class));
        for (boolean deliveryFirst : new boolean[]{false, true}) {
            UUID id = UUID.randomUUID();
            var result = service.receive(1, id);
            Runnable timeout = (Runnable) ReflectionTestUtils.getField(result, "timeoutCallback");
            if (deliveryFirst) {
                assertTrue(service.deliver(1, id, offer()));
                timeout.run();
            } else {
                timeout.run();
                assertFalse(service.deliver(1, id, offer()));
            }
            assertEquals(deliveryFirst ? 200 : 204, ((ResponseEntity<?>) result.getResult()).getStatusCode().value());
        }
        try (var executor = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 100; i++) {
                UUID id = UUID.randomUUID();
                var result = service.receive(1, id);
                Runnable timeout = (Runnable) ReflectionTestUtils.getField(result, "timeoutCallback");
                Runnable completion = (Runnable) ReflectionTestUtils.getField(result, "completionCallback");
                CountDownLatch start = new CountDownLatch(1);
                var delivery = executor.submit(() -> { start.await(); return service.deliver(1, id, offer()); });
                var expiry = executor.submit(() -> { start.await(); timeout.run(); return null; });
                start.countDown();
                boolean delivered = delivery.get(3, TimeUnit.SECONDS);
                expiry.get(3, TimeUnit.SECONDS);
                assertEquals(delivered ? 200 : 204, ((ResponseEntity<?>) result.getResult()).getStatusCode().value());
                assertFalse(service.deliver(1, id, offer()));
                UUID next = UUID.randomUUID();
                service.receive(1, next);
                completion.run();
                assertTrue(service.deliver(1, next, offer()));
            }
        }
        assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(service, "waitingRequests")).isEmpty());
    }

    @Test void failedOldEligibilityDoesNotRemoveNewGenerationAndUnknownDeletesDoNotAccumulate() throws Exception {
        var eligibility = mock(TaskReceiveEligibilityService.class);
        var service = new TaskReceiveService(eligibility, true, Duration.ofSeconds(30), properties(), mock(ApplicationEventPublisher.class), mock(TaskDeliveryService.class));
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(call -> {
            checking.countDown();
            if (!resume.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("조회 재개 실패");
            throw new IllegalStateException("이전 조회 실패");
        }).doNothing().when(eligibility).requireReady(1);
        UUID first = UUID.randomUUID();
        try (var executor = Executors.newSingleThreadExecutor()) {
            var old = executor.submit(() -> service.receive(1, first));
            try {
                assertTrue(checking.await(3, TimeUnit.SECONDS));
                assertTrue(service.cancel(1, first));
                UUID next = UUID.randomUUID();
                service.receive(1, next);
                resume.countDown();
                assertThrows(ExecutionException.class, () -> old.get(3, TimeUnit.SECONDS));
                assertTrue(service.deliver(1, next, offer()));
            } finally { resume.countDown(); }
        }
        for (int i = 0; i < 1_000; i++) assertFalse(service.cancel(1, UUID.randomUUID()));
        assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(service, "waitingRequests")).isEmpty());
    }

    @Test void disabledNewAssignmentsDoNotCheckEligibility() {
        var eligibility = mock(TaskReceiveEligibilityService.class);
        var service = new TaskReceiveService(eligibility, false, Duration.ofSeconds(30), properties(), mock(ApplicationEventPublisher.class), mock(TaskDeliveryService.class));
        var failure = assertThrows(BusinessException.class, () -> service.receive(1, UUID.randomUUID()));
        assertEquals("TASK_RECEIVE_DISABLED", failure.getErrorCode().getCode());
        verifyNoInteractions(eligibility);
    }

    @Test void cancelledReplayLookupCannotDeliverToNewGenerationAndRollbackCanReplay() throws Exception {
        var delivery = mock(TaskDeliveryService.class);
        var eligibility = mock(TaskReceiveEligibilityService.class);
        var pull = new SchedulingProperties(Mode.PULL, Duration.ofSeconds(1), 64);
        var service = new TaskReceiveService(eligibility, false, Duration.ofSeconds(30), pull, mock(ApplicationEventPublisher.class), delivery);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        when(delivery.current(1)).thenAnswer(call -> {
            entered.countDown(); assertTrue(release.await(3, TimeUnit.SECONDS));
            return Optional.of(offer());
        }).thenReturn(Optional.of(offer()));
        UUID old = UUID.randomUUID();
        // POST가 서비스에 들어오기 전 DELETE가 먼저 와도 미래 UUID tombstone을 무제한 저장하지 않는다.
        assertFalse(service.cancel(1, old));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var previous = executor.submit(() -> service.receive(1, old));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertTrue(service.cancel(1, old));
                var next = service.receive(1, UUID.randomUUID());
                assertEquals(200, ((ResponseEntity<?>) next.getResult()).getStatusCode().value());
                release.countDown();
                assertEquals(204, ((ResponseEntity<?>) previous.get(3, TimeUnit.SECONDS).getResult()).getStatusCode().value());
            } finally { release.countDown(); service.destroy(); }
        }
        verifyNoInteractions(eligibility);
    }

    @Test void deliveryBeforeRegistrationOrAfterShutdownDoesNotInventAnAssignment() {
        var service = new TaskReceiveService(mock(TaskReceiveEligibilityService.class), true, Duration.ofSeconds(30), properties(), mock(ApplicationEventPublisher.class), mock(TaskDeliveryService.class));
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
                    () -> new TaskReceiveService(mock(TaskReceiveEligibilityService.class), true, timeout, properties(), mock(ApplicationEventPublisher.class), mock(TaskDeliveryService.class)));
        }
    }
}
