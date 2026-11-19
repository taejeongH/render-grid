package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.SchedulingProperties.Mode;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.domain.task.service.CentralTaskScheduler;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskAssignmentService.AssignedDelivery;
import io.rendergrid.server.domain.task.service.TaskReceiveService;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CentralTaskSchedulerTest {
    private final TaskAssignmentService taskAssignmentService = mock(TaskAssignmentService.class);
    private final TaskReceiveService taskReceiveService = mock(TaskReceiveService.class);
    private final SchedulingProperties properties = new SchedulingProperties(Mode.CENTRAL_LONG_POLL, Duration.ofSeconds(1), 64);

    @BeforeEach void readyReceiver() {
        when(taskReceiveService.readyRequests()).thenReturn(Map.of(1L, UUID.randomUUID()));
    }

    @Test void noReceiverDoesNotEnterAssignmentTransaction() throws Exception {
        when(taskReceiveService.readyRequests()).thenReturn(Map.of());
        var scheduler = new CentralTaskScheduler(taskAssignmentService, taskReceiveService, properties, true);
        try { scheduler.requestExecution(); awaitIdle(scheduler); verifyNoInteractions(taskAssignmentService); }
        finally { scheduler.destroy(); }
    }

    @Test void readinessEventDuringEmptyPrecheckStillGetsAnotherTurn() throws Exception {
        CountDownLatch checking = new CountDownLatch(1), resume = new CountDownLatch(1);
        when(taskReceiveService.readyRequests()).thenAnswer(call -> {
            checking.countDown(); assertTrue(resume.await(3, TimeUnit.SECONDS)); return Map.of();
        }).thenReturn(Map.of(1L, UUID.randomUUID()));
        var scheduler = new CentralTaskScheduler(taskAssignmentService, taskReceiveService, properties, true);
        try {
            scheduler.requestExecution();
            assertTrue(checking.await(3, TimeUnit.SECONDS));
            scheduler.requestExecution();
            resume.countDown();
            verify(taskAssignmentService, timeout(3000)).assignNext();
            awaitIdle(scheduler);
        } finally { resume.countDown(); scheduler.destroy(); }
    }

    @Test void batchLimitSchedulesContinuationWithoutAnotherEvent() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger observedAtYield = new AtomicInteger(-1);
        when(taskReceiveService.deliver(anyLong(), any(), any())).thenReturn(true);
        var scheduler = new CentralTaskScheduler(taskAssignmentService, taskReceiveService, properties, true);
        ExecutorService executor = (ExecutorService) ReflectionTestUtils.getField(scheduler, "executor");
        when(taskAssignmentService.assignNext()).thenAnswer(call -> {
            int count = calls.incrementAndGet();
            if (count == 1) executor.execute(() -> observedAtYield.set(calls.get()));
            return count <= 65 ? Optional.of(delivery()) : Optional.empty();
        });
        try {
            scheduler.requestExecution();
            verify(taskAssignmentService, timeout(3000).times(66)).assignNext();
            awaitIdle(scheduler);
            assertEquals(64, observedAtYield.get());
            verify(taskReceiveService, times(65)).deliver(anyLong(), any(), any());
        } finally { scheduler.destroy(); }
    }

    @Test void eventDuringRunningBatchIsNotLostAndOnlyOneAssignmentRunsAtATime() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger active = new AtomicInteger();
        when(taskAssignmentService.assignNext()).thenAnswer(call -> {
            assertEquals(1, active.incrementAndGet());
            try {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown();
                    assertTrue(resume.await(3, TimeUnit.SECONDS));
                }
                return Optional.empty();
            } finally { active.decrementAndGet(); }
        });
        var scheduler = new CentralTaskScheduler(taskAssignmentService, taskReceiveService, properties, true);
        try {
            scheduler.requestExecution();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            for (int i = 0; i < 100; i++) scheduler.requestExecution();
            resume.countDown();
            verify(taskAssignmentService, timeout(3000).times(2)).assignNext();
            awaitIdle(scheduler);
            assertEquals(2, calls.get());
        } finally { resume.countDown(); scheduler.destroy(); }
    }

    @Test void databaseFailureDoesNotSpinAndRescanRestartsTheLoop() throws Exception {
        when(taskAssignmentService.assignNext()).thenThrow(new IllegalStateException("테스트 DB 오류")).thenReturn(Optional.empty());
        var scheduler = new CentralTaskScheduler(taskAssignmentService, taskReceiveService, properties, true);
        try {
            scheduler.requestExecution();
            verify(taskAssignmentService, timeout(3000)).assignNext();
            awaitIdle(scheduler);
            verify(taskAssignmentService, times(1)).assignNext();
            scheduler.rescan();
            verify(taskAssignmentService, timeout(3000).times(2)).assignNext();
        } finally { scheduler.destroy(); }
    }

    @Test void pullDefaultDoesNotRunAndCentralRequiresExplicitTestOptIn() throws Exception {
        var pull = new CentralTaskScheduler(taskAssignmentService, taskReceiveService,
                new SchedulingProperties(Mode.PULL, Duration.ofSeconds(1), 64), false);
        try { pull.requestExecution(); pull.rescan(); verifyNoInteractions(taskAssignmentService); }
        finally { pull.destroy(); }
        assertThrows(IllegalArgumentException.class,
                () -> new CentralTaskScheduler(taskAssignmentService, taskReceiveService, properties, false));
    }

    private AssignedDelivery delivery() {
        return new AssignedDelivery(1, UUID.randomUUID(), new ReceiveTaskResponse(1, 2, Instant.now().plusSeconds(60), 3,
                "scene.blend", "Scene", 1, "CYCLES", "CPU", "a".repeat(64), 1));
    }

    private void awaitIdle(CentralTaskScheduler scheduler) throws Exception {
        AtomicBoolean scheduled = (AtomicBoolean) ReflectionTestUtils.getField(scheduler, "scheduled");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (scheduled.get()) {
            if (System.nanoTime() >= deadline) fail("중앙 실행 종료 대기 실패");
            Thread.sleep(5);
        }
    }
}
