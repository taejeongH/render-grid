package io.rendergrid.worker;

import java.util.List;
import java.util.logging.Logger;
import java.util.logging.Level;
import java.util.concurrent.*;

public final class WorkerExecutionSlot implements AutoCloseable {
    public interface Execution {
        // 실행 시작과 취소가 경합할 수 있으므로 구현체는 시작 전 취소도 기억해야 한다.
        // 구현체는 준비·보고·프로세스 정리가 끝난 뒤 반환해야 슬롯이 안전하게 재사용된다.
        void run() throws Exception;
        /**
         * 같은 활성 Attempt에 취소를 한 번 요청하되 취소 처리 중에도 슬롯 조회를 허용한다.
         * 실행이 반환되기 전에는 슬롯을 반환하지 않으며 취소 자체가 실패하면 다음 요청을 허용한다.
         */
        // 실제 슬롯 반환과 분리하여 실행 중단을 요청한다. 호출 시점에는 run이 시작되지 않았을 수도 있다.
        void cancel();
        // 같은 실행 큐에서 run 반환 뒤 호출해 중단 확인을 외부에 보고한다.
        default void confirmCancellation() throws Exception {}
        // 실제 프로세스 종료가 확인되지 않으면 실패 반환 뒤에도 슬롯을 점유한다.
        default boolean isStopped() { return true; }
        default boolean hasPendingSubmission() { return false; }
    }

    private record ActiveExecution(long attemptId, Execution execution) {}
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("worker-render").factory());
    private ActiveExecution activeExecution;
    private ActiveExecution lastExecution;
    private Long confirmationAttemptId;
    private boolean cancellationRequested;
    private boolean closed;
    private boolean recoveryPending;
    private boolean retainedSubmission;
    private boolean retentionPressure;
    public record Snapshot(List<Long> activeAttemptIds, int availableSlots) {}

    synchronized void recoveryPending(boolean pending) {
        recoveryPending = pending;
        if (!pending) retainedSubmission = false;
    }
    synchronized boolean retentionPressure(boolean pressure) {
        boolean changed = retentionPressure != pressure;
        retentionPressure = pressure;
        return changed;
    }
    public synchronized int availableSlots() { return activeExecution == null && !recoveryPending && !retainedSubmission && !retentionPressure ? 1 : 0; }
    public synchronized Snapshot snapshot() { return new Snapshot(activeAttemptIds(), availableSlots()); }

    /**
     * 단일 슬롯에 Attempt를 먼저 등록한 뒤 전용 큐에서 실행한다.
     * 실행의 정리와 보고가 반환된 뒤 슬롯을 비우고 호출자에게 완료 또는 실패를 전달한다.
     */
    public synchronized CompletionStage<Void> submit(long attemptId, Execution execution) {
        if (closed || activeExecution != null || recoveryPending || retainedSubmission || retentionPressure) { throw new IllegalStateException("Worker 실행 슬롯을 사용할 수 없습니다."); }
        if (attemptId < 1 || execution == null) { throw new IllegalArgumentException("유효한 Attempt와 실행 작업이 필요합니다."); }
        activeExecution = new ActiveExecution(attemptId, execution);
        cancellationRequested = false;
        CompletableFuture<Void> completion = new CompletableFuture<>();
        executor.execute(() -> {
            Throwable executionFailure = null;
            try {
                execution.run();
            } catch (Throwable failure) {
                executionFailure = failure;
            } finally {
                synchronized (this) {
                    retainedSubmission = retainedSubmission || execution.hasPendingSubmission();
                    if (execution.isStopped()) { lastExecution = activeExecution; activeExecution = null; }
                }
            }
            if (executionFailure == null) { completion.complete(null); }
            else { completion.completeExceptionally(executionFailure); }
        });
        return completion.minimalCompletionStage();
    }

    /**
     * 준비·렌더·보고가 끝나지 않은 실행 하나를 Heartbeat와 claim 제어용으로 반환한다.
     */
    public synchronized List<Long> activeAttemptIds() {
        return activeExecution == null ? List.of() : List.of(activeExecution.attemptId());
    }

    /**
     * 같은 활성 Attempt에 취소를 한 번 요청하되 취소 처리 중에도 슬롯 조회를 허용한다.
     * 실행이 반환되기 전에는 슬롯을 반환하지 않으며 취소 자체가 실패하면 다음 요청을 허용한다.
     */
    public void cancel(long attemptId) {
        ActiveExecution target;
        synchronized (this) {
            if (activeExecution == null || activeExecution.attemptId() != attemptId || cancellationRequested) { return; }
            target = activeExecution;
            cancellationRequested = true;
        }
        // 취소 처리 중에도 활성 Attempt 조회를 허용하고 실제 실행 종료까지 슬롯을 유지한다.
        try {
            target.execution().cancel();
        } catch (RuntimeException | Error failure) {
            synchronized (this) { if (activeExecution == target) { cancellationRequested = false; } }
            throw failure;
        }
    }

    /**
     * 활성 실행 또는 마지막 실행의 취소 확인을 렌더 큐 뒤에 예약해 실행 종료와 순서를 보장한다.
     * 전송 실패 시 대상 표시를 해제해 다음 Heartbeat의 반복 명령으로 다시 확인할 수 있다.
     */
    public void cancelAndConfirm(long attemptId) {
        ActiveExecution target;
        synchronized (this) {
            if (Long.valueOf(attemptId).equals(confirmationAttemptId)) return;
            target = activeExecution != null && activeExecution.attemptId() == attemptId ? activeExecution
                    : lastExecution != null && lastExecution.attemptId() == attemptId ? lastExecution : null;
        }
        if (target == null) return;
        cancel(attemptId);
        synchronized (this) { confirmationAttemptId = attemptId; }
        // 실행 종료 뒤 확인하므로 시작 전 취소와 실행 종료 직후 도착한 응답도 처리한다.
        executor.execute(() -> {
            try {
                if (!target.execution().isStopped()) throw new IllegalStateException("실행 종료가 확인되지 않아 중단 확인을 보낼 수 없습니다.");
                target.execution().confirmCancellation();
                synchronized (this) {
                    if (activeExecution == target) { lastExecution = target; activeExecution = null; }
                    if (!target.execution().hasPendingSubmission()) retainedSubmission = false;
                }
            }
            catch (Exception failure) {
                synchronized (this) { confirmationAttemptId = null; }
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                Logger.getLogger(WorkerExecutionSlot.class.getName())
                        .log(Level.WARNING, "취소 확인 보고에 실패했습니다.", failure);
            }
        });
    }

    /**
     * 새 실행을 차단하고 활성 실행을 취소한 뒤 큐 종료를 기다린다.
     * 취소 실패와 종료 정리 실패가 함께 발생해도 둘 다 보존한다.
     */
    @Override public void close() {
        Long attemptId;
        synchronized (this) {
            closed = true;
            attemptId = activeExecution == null ? null : activeExecution.attemptId();
        }
        Throwable cancellationFailure = null;
        try {
            if (attemptId != null) { cancel(attemptId); }
        } catch (RuntimeException | Error failure) {
            cancellationFailure = failure;
        }
        try {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Worker 실행 작업이 종료되지 않았습니다.");
                    }
                }
            } catch (InterruptedException failure) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Worker 실행 종료 대기가 중단되었습니다.", failure);
            }
        } catch (RuntimeException | Error cleanupFailure) {
            if (cancellationFailure == null) { throw cleanupFailure; }
            cancellationFailure.addSuppressed(cleanupFailure);
        }
        if (cancellationFailure instanceof RuntimeException failure) { throw failure; }
        if (cancellationFailure instanceof Error failure) { throw failure; }
    }
}
