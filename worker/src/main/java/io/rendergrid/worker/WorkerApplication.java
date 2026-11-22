package io.rendergrid.worker;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.lang.management.ManagementFactory;
import com.sun.management.OperatingSystemMXBean;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

public final class WorkerApplication {
    private WorkerApplication() {}

    /**
     * 작업 공간을 독점하고 새 Worker로 등록한 뒤 Heartbeat와 단일 렌더 큐를 독립 실행한다.
     * 빈 슬롯에서 설정한 모드의 요청만 보내며 종료 신호를 받으면 수신 대기와 실행 자원을 닫는다.
     */
    public static void main(String[] args) throws Exception {
        WorkerConfiguration workerConfiguration = WorkerConfiguration.fromEnvironment(System.getenv());
        SubmissionConfiguration submissionConfiguration = SubmissionConfiguration.fromEnvironment(System.getenv());
        if (workerConfiguration.memoryConfiguration() != null) workerConfiguration.memoryConfiguration().validate();
        String assignmentMode = System.getenv().getOrDefault("WORKER_ASSIGNMENT_MODE", "PULL");
        if (!Set.of("PULL", "CENTRAL_LONG_POLL").contains(assignmentMode)) {
            throw new IllegalArgumentException("WORKER_ASSIGNMENT_MODE는 PULL 또는 CENTRAL_LONG_POLL이어야 합니다.");
        }
        boolean central = "CENTRAL_LONG_POLL".equals(assignmentMode);
        Semaphore claimWakeup = new Semaphore(0);
        CountDownLatch stop = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        var activeReceiver = new AtomicReference<WorkerTaskReceiver>();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stop.countDown();
            claimWakeup.release();
            WorkerTaskReceiver receiver = activeReceiver.get();
            if (receiver != null) receiver.close();
            try {
                if (!stopped.await(40, TimeUnit.SECONDS)) {
                    System.err.println("Worker 종료 처리가 제한 시간 안에 완료되지 않았습니다.");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                failure.printStackTrace(System.err);
            }
        }, "worker-shutdown"));
        try (WorkerWorkspace workspace = new WorkerWorkspace(workerConfiguration.workDirectory());
             WorkerApiClient workerApiClient = new WorkerApiClient(workerConfiguration);
             WorkerExecutionSlot workerExecutionSlot = new WorkerExecutionSlot()) {
            Long memoryBytes = null;
            if (ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean os) {
                long total = os.getTotalMemorySize();
                if (total > 0) { memoryBytes = total; }
            }
            long workerId = workerApiClient.register(Runtime.getRuntime().availableProcessors(), memoryBytes);
            SubmissionRecovery submissionRecovery = new SubmissionRecovery(workerConfiguration.workDirectory(), workerApiClient,
                    submissionConfiguration);
            // 기동 복구 전에는 첫 Heartbeat부터 보관 제출이 없는 유휴 상태로 보고하지 않는다.
            workerExecutionSlot.recoveryPending(true);
            try (WorkerHeartbeat workerHeartbeat = new WorkerHeartbeat(workerApiClient, workerExecutionSlot, workerId, workerConfiguration.heartbeatInterval());
                 WorkerTaskReceiver receiver = central ? new WorkerTaskReceiver(workerConfiguration, workerId) : null) {
                activeReceiver.set(receiver);
                System.out.printf("Worker 등록 완료. ID=%d 이름=%s%n", workerId, workerConfiguration.name());
                long recoveredGeneration = -1;
                boolean recovered = false;
                boolean reportSlot = true;
                while (stop.getCount() != 0) {
                    if (workerExecutionSlot.activeAttemptIds().isEmpty()) {
                        try {
                            // 직렬화된 최초 보고와 완료 후 보고로 복구 세대 및 현재 슬롯을 확인한다.
                            if (reportSlot) {
                                workerHeartbeat.reportBeforeClaim();
                                reportSlot = false;
                            }
                            long generation = workerHeartbeat.connectionGeneration();
                            if (generation > 0 && generation != recoveredGeneration) {
                                recoveredGeneration = generation;
                                workerExecutionSlot.recoveryPending(true);
                                recovered = submissionRecovery.recover();
                                workerExecutionSlot.recoveryPending(!recovered);
                                reportSlot = true;
                            }
                            boolean underPressure = submissionRecovery.underPressure();
                            if (workerExecutionSlot.retentionPressure(underPressure)) reportSlot = true;
                            if (!recovered || workerExecutionSlot.availableSlots() == 0) {
                                claimWakeup.tryAcquire(workerConfiguration.claimInterval().toMillis(), TimeUnit.MILLISECONDS);
                                continue;
                            }
                            // 복구 중 보고한 슬롯 0을 성공 뒤 최신 값으로 다시 인정받는다.
                            if (reportSlot) {
                                workerHeartbeat.reportBeforeClaim();
                                reportSlot = false;
                            }
                            ResultJournal.Entry receipt = null;
                            AssignedTask assignedTask;
                            if (central) {
                                ReceivedTask receivedTask = receiver.receive();
                                if (TestPerformanceEvents.enabled() && receivedTask != null) TestPerformanceEvents.record("worker_received", receivedTask.attemptId());
                                receipt = receivedTask == null ? null : submissionRecovery.journal().receive(receivedTask, workerId);
                                if (TestPerformanceEvents.enabled() && receivedTask != null) TestPerformanceEvents.record("receipt_stored", receivedTask.attemptId());
                                assignedTask = receipt == null ? null : receipt.task();
                            } else assignedTask = workerApiClient.claim(workerId);
                            if (central && assignedTask == null) continue;
                            if (assignedTask != null) {
                                if (TestPerformanceEvents.enabled() && !central) TestPerformanceEvents.record("worker_received", assignedTask.attemptId());
                                reportSlot = true;
                                workerExecutionSlot.submit(assignedTask.attemptId(),
                                        receipt == null ? new BlenderExecution(workerConfiguration, workerApiClient, assignedTask, workerId, submissionRecovery)
                                                : new WorkerDeliveryExecution(workerConfiguration, workerApiClient, submissionRecovery, receipt))
                                        .whenComplete((ignored, failure) -> {
                                            if (failure != null) Logger.getLogger(WorkerApplication.class.getName())
                                                    .log(Level.SEVERE, "렌더링 실행 또는 보고에 실패했습니다.", failure);
                                            // 슬롯의 실제 종료·보관 판정이 끝난 뒤 다음 요청을 깨운다.
                                            claimWakeup.release();
                                        });
                            }
                        } catch (IOException | RuntimeException failure) {
                            Logger.getLogger(WorkerApplication.class.getName()).log(Level.WARNING, "Task 요청에 실패했습니다. 다음 주기에 다시 요청합니다.", failure);
                        }
                    }
                    claimWakeup.tryAcquire(workerConfiguration.claimInterval().toMillis(), TimeUnit.MILLISECONDS);
                }
            }
        } finally { stopped.countDown(); }
    }
}
