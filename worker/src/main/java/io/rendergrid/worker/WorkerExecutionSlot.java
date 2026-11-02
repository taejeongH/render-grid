package io.rendergrid.worker;

import java.util.List;
import java.util.logging.Logger;
import java.util.logging.Level;
import java.util.concurrent.*;

public final class WorkerExecutionSlot implements AutoCloseable {
    public interface Execution {
        // 실행 시작과 취소가 경합할 수 있으므로 구현체는 시작 전 취소도 기억해야 한다.
        void run() throws Exception;
        void cancel();
        default void confirmCancellation() throws Exception {}
    }

    private record ActiveExecution(long attemptId, Execution execution) {}
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("worker-render").factory());
    private ActiveExecution activeExecution;
    private ActiveExecution lastExecution;
    private Long confirmationAttemptId;
    private boolean cancellationRequested;
    private boolean closed;

    public synchronized CompletionStage<Void> submit(long attemptId, Execution execution) {
        if (closed || activeExecution != null) { throw new IllegalStateException("Worker 실행 슬롯을 사용할 수 없습니다."); }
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
                synchronized (this) { lastExecution = activeExecution; activeExecution = null; }
            }
            if (executionFailure == null) { completion.complete(null); }
            else { completion.completeExceptionally(executionFailure); }
        });
        return completion.minimalCompletionStage();
    }

    public synchronized List<Long> activeAttemptIds() {
        return activeExecution == null ? List.of() : List.of(activeExecution.attemptId());
    }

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
            try { target.execution().confirmCancellation(); }
            catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                Logger.getLogger(WorkerExecutionSlot.class.getName())
                        .log(Level.WARNING, "취소 확인 보고에 실패했습니다.", failure);
            }
        });
    }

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
