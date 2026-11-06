package io.rendergrid.worker;

import java.util.concurrent.CountDownLatch;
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
        CountDownLatch stop = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stop.countDown();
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
            try (WorkerHeartbeat workerHeartbeat = new WorkerHeartbeat(workerApiClient, workerExecutionSlot, workerId, workerConfiguration.heartbeatInterval())) {
                System.out.printf("Worker 등록 완료. ID=%d 이름=%s%n", workerId, workerConfiguration.name());
                long recoveredGeneration = -1;
                boolean recovered = false;
                while (stop.getCount() != 0) {
                    if (workerExecutionSlot.activeAttemptIds().isEmpty()) {
                        try {
                            long generation = workerHeartbeat.connectionGeneration();
                            if (generation > 0 && generation != recoveredGeneration) {
                                recoveredGeneration = generation;
                                workerExecutionSlot.recoveryPending(true);
                                recovered = submissionRecovery.recover();
                                workerExecutionSlot.recoveryPending(!recovered);
                            }
                            if (!recovered || workerExecutionSlot.availableSlots() == 0 || submissionRecovery.underPressure()) {
                                stop.await(workerConfiguration.heartbeatInterval().toMillis(), TimeUnit.MILLISECONDS);
                                continue;
                            }
                            AssignedTask assignedTask = workerApiClient.claim(workerId);
                            if (assignedTask != null) {
                                workerExecutionSlot.submit(assignedTask.attemptId(),
                                        new BlenderExecution(workerConfiguration, workerApiClient, assignedTask, workerId, submissionRecovery))
                                        .whenComplete((ignored, failure) -> {
                                            if (failure != null) Logger.getLogger(WorkerApplication.class.getName())
                                                    .log(Level.SEVERE, "렌더링 실행 또는 보고에 실패했습니다.", failure);
                                            try {
                                                if (submissionRecovery.hasPendingResults()) workerExecutionSlot.recoveryPending(true);
                                            } catch (IOException journalFailure) {
                                                workerExecutionSlot.recoveryPending(true);
                                                Logger.getLogger(WorkerApplication.class.getName()).log(Level.SEVERE, "제출 보관 상태를 확인하지 못해 신규 claim을 중단합니다.", journalFailure);
                                            }
                                        });
                            }
                        } catch (IOException | RuntimeException failure) {
                            Logger.getLogger(WorkerApplication.class.getName()).log(Level.WARNING, "Task 요청에 실패했습니다. 다음 주기에 다시 요청합니다.", failure);
                        }
                    }
                    stop.await(workerConfiguration.heartbeatInterval().toMillis(), TimeUnit.MILLISECONDS);
                }
            }
        } finally { stopped.countDown(); }
    }
}
