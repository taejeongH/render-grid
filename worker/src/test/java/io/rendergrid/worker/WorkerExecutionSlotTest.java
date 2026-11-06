package io.rendergrid.worker;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkerExecutionSlotTest {
    @Test void completionNotificationCannotExposeAnIdleSlotWhileSubmissionIsRetained() throws Exception {
        try (WorkerExecutionSlot slot = new WorkerExecutionSlot()) {
            var execution = new WorkerExecutionSlot.Execution() {
                @Override public void run() {}
                @Override public void cancel() {}
                @Override public boolean hasPendingSubmission() { return true; }
            };
            slot.submit(1, execution).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(slot.activeAttemptIds().isEmpty());
            assertEquals(0, slot.snapshot().availableSlots());
            assertThrows(IllegalStateException.class, () -> slot.submit(2, execution));
            slot.recoveryPending(false);
            assertEquals(1, slot.snapshot().availableSlots());
        }
    }

    @Test void failedExecutionCannotReturnSlotBeforeActualStopAndConfirmationCanReleaseItLater() throws Exception {
        AtomicBoolean stopped = new AtomicBoolean();
        CountDownLatch confirmed = new CountDownLatch(1);
        try (WorkerExecutionSlot slot = new WorkerExecutionSlot()) {
            var execution = new WorkerExecutionSlot.Execution() {
                @Override public void run() { throw new IllegalStateException("종료 확인 실패"); }
                @Override public void cancel() {}
                @Override public boolean isStopped() { return stopped.get(); }
                @Override public void confirmCancellation() { confirmed.countDown(); }
            };
            assertThrows(ExecutionException.class, () -> slot.submit(1, execution).toCompletableFuture().get(5, TimeUnit.SECONDS));
            assertEquals(List.of(1L), slot.snapshot().activeAttemptIds());
            assertEquals(0, slot.snapshot().availableSlots());
            assertThrows(IllegalStateException.class, () -> slot.submit(2, execution));
            stopped.set(true);
            slot.cancelAndConfirm(1);
            assertTrue(confirmed.await(5, TimeUnit.SECONDS));
        }
    }

    @Test void diskRecoveryAndExhaustedSubmissionAreNotIdleSlotsEvenWithoutRunningBlender() {
        try (WorkerExecutionSlot slot = new WorkerExecutionSlot()) {
            slot.recoveryPending(true);
            assertEquals(List.of(), slot.snapshot().activeAttemptIds());
            assertEquals(0, slot.snapshot().availableSlots());
            slot.recoveryPending(false);
            assertEquals(1, slot.snapshot().availableSlots());
        }
    }

    @Test void heldFilesDoNotOccupyExecutionButRetentionPressureStillBlocksSlotAndSubmission() {
        try (WorkerExecutionSlot slot = new WorkerExecutionSlot()) {
            assertEquals(1, slot.availableSlots());
            assertTrue(slot.retentionPressure(true));
            assertEquals(0, slot.snapshot().availableSlots());
            assertThrows(IllegalStateException.class, () -> slot.submit(1, new WorkerExecutionSlot.Execution() {
                public void run() {}
                public void cancel() {}
            }));
            assertTrue(slot.retentionPressure(false));
            assertEquals(1, slot.availableSlots());
        }
    }
}
