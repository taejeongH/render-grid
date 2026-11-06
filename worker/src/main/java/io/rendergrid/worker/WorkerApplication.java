package io.rendergrid.worker;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.lang.management.ManagementFactory;
import com.sun.management.OperatingSystemMXBean;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.io.IOException;

public final class WorkerApplication {
    private WorkerApplication() {}

    /**
     * 작업 공간을 독점하고 새 Worker로 등록한 뒤 Heartbeat와 단일 렌더 큐를 독립 실행한다.
     * 빈 슬롯일 때만 Pull 요청을 보내며 종료 신호를 받으면 Heartbeat와 실행 자원을 순서대로 닫는다.
     */
    public static void main(String[] args) throws Exception {
        WorkerConfiguration workerConfiguration = WorkerConfiguration.fromEnvironment(System.getenv());
        SubmissionConfiguration submissionConfiguration = SubmissionConfiguration.fromEnvironment(System.getenv());
        Semaphore claimWakeup = new Semaphore(0);
        CountDownLatch stop = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stop.countDown();
            claimWakeup.release();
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
            try (WorkerHeartbeat workerHeartbeat = new WorkerHeartbeat(workerApiClient, workerExecutionSlot, workerId, workerConfiguration.heartbeatInterval())) {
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
                            AssignedTask assignedTask = workerApiClient.claim(workerId);
                            if (assignedTask != null) {
                                reportSlot = true;
                                workerExecutionSlot.submit(assignedTask.attemptId(),
                                        new BlenderExecution(workerConfiguration, workerApiClient, assignedTask, workerId, submissionRecovery))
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
