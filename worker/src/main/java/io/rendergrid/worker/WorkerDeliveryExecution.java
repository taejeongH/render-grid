package io.rendergrid.worker;

import java.util.Set;

/** 수신 확인도 활성 슬롯 안에서 수행하여 Heartbeat의 Lease 갱신 및 취소와 함께 관리한다. */
final class WorkerDeliveryExecution implements WorkerExecutionSlot.Execution {
    private final WorkerConfiguration workerConfiguration;
    private final WorkerApiClient workerApiClient;
    private final SubmissionRecovery submissionRecovery;
    private ResultJournal.Entry entry;
    private WorkerExecutionSlot.Execution execution;
    private boolean cancelled;
    private Thread thread;

    WorkerDeliveryExecution(WorkerConfiguration workerConfiguration, WorkerApiClient workerApiClient,
                            SubmissionRecovery submissionRecovery, ResultJournal.Entry entry) {
        if (!Set.of("RECEIVED_LOCAL", "ACK_CONFIRMED").contains(entry.phase())) {
            throw new IllegalArgumentException("아직 기동하지 않은 수신 기록만 실행할 수 있습니다.");
        }
        this.workerConfiguration = workerConfiguration;
        this.workerApiClient = workerApiClient;
        this.submissionRecovery = submissionRecovery;
        this.entry = entry;
    }

    /** HTTP 확인 응답과 로컬 확인 기록을 모두 확보한 뒤에만 기존 렌더 실행으로 연결한다. */
    @Override public void run() throws Exception {
        synchronized (this) {
            if (cancelled) throw new InterruptedException("수신 확인 전에 취소되었습니다.");
            thread = Thread.currentThread();
        }
        try {
            workerApiClient.received(entry);
            if (TestPerformanceEvents.enabled()) TestPerformanceEvents.record("ack_response", entry.task().attemptId());
            synchronized (this) {
                if (cancelled) throw new InterruptedException("수신 확인 중 취소되었습니다.");
                entry = submissionRecovery.journal().acknowledged(entry);
                if (TestPerformanceEvents.enabled()) TestPerformanceEvents.record("ack_stored", entry.task().attemptId());
                execution = new BlenderExecution(workerConfiguration, workerApiClient, entry.task(), entry.workerId(), submissionRecovery, entry);
            }
            execution.run();
        } finally { synchronized (this) { thread = null; } }
    }

    @Override public synchronized void cancel() {
        cancelled = true;
        if (execution != null) execution.cancel();
        else if (thread != null) thread.interrupt();
    }
    @Override public synchronized boolean isStopped() { return execution == null || execution.isStopped(); }
    @Override public synchronized boolean hasPendingSubmission() { return execution != null && execution.hasPendingSubmission(); }
    @Override public void confirmCancellation() throws Exception {
        if (execution != null) execution.confirmCancellation();
        else submissionRecovery.confirmCancellation(entry, workerApiClient.cancelled(entry.task().attemptId(), entry.workerId()));
    }
}
