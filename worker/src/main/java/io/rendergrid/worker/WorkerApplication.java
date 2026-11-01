package io.rendergrid.worker;

import java.util.concurrent.CountDownLatch;

public final class WorkerApplication {
    private WorkerApplication() {}

    public static void main(String[] args) throws Exception {
        WorkerConfiguration config = WorkerConfiguration.fromEnvironment(System.getenv());
        CountDownLatch stop = new CountDownLatch(1);
        try (WorkerWorkspace workspace = new WorkerWorkspace(config.workDirectory())) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                stop.countDown();
            }, "worker-shutdown"));
            System.out.printf("Worker %s started. Server=%s workspace=%s%n",
                    config.name(), config.serverUrl(), config.workDirectory());
            System.out.println("Bootstrap mode: registration, heartbeat and rendering are not implemented yet.");
            stop.await();
        }
    }
}
