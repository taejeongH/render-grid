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

    public static void main(String[] args) throws Exception {
        WorkerConfiguration workerConfiguration = WorkerConfiguration.fromEnvironment(System.getenv());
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
            try (WorkerHeartbeat workerHeartbeat = new WorkerHeartbeat(workerApiClient, workerExecutionSlot, workerId, workerConfiguration.heartbeatInterval())) {
                System.out.printf("Worker 등록 완료. ID=%d 이름=%s%n", workerId, workerConfiguration.name());
                while (stop.getCount() != 0) {
                    if (workerExecutionSlot.activeAttemptIds().isEmpty()) {
                        try {
                            AssignedTask assignedTask = workerApiClient.claim(workerId);
                            if (assignedTask != null) {
                                workerExecutionSlot.submit(assignedTask.attemptId(),
                                        new BlenderExecution(workerConfiguration, workerApiClient, assignedTask, workerId))
                                        .whenComplete((ignored, failure) -> {
                                            if (failure != null) Logger.getLogger(WorkerApplication.class.getName())
                                                    .log(Level.SEVERE, "렌더링 실행 또는 보고에 실패했습니다.", failure);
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
