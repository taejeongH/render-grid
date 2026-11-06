package io.rendergrid.worker;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;

public final class WorkerHeartbeat implements AutoCloseable {
    private static final Logger logger = Logger.getLogger(WorkerHeartbeat.class.getName());
    private final WorkerApiClient workerApiClient;
    private final WorkerExecutionSlot workerExecutionSlot;
    private final long workerId;
    private boolean connected;
    private Set<Long> lastRejected = Set.of();
    private volatile long connectionGeneration;

    long connectionGeneration() { return connectionGeneration; }
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("worker-heartbeat").factory());

    public WorkerHeartbeat(WorkerApiClient workerApiClient, WorkerExecutionSlot workerExecutionSlot, long workerId, Duration interval) {
        this.workerApiClient = workerApiClient;
        this.workerExecutionSlot = workerExecutionSlot;
        this.workerId = workerId;
        scheduler.scheduleWithFixedDelay(this::report, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * 실행과 독립된 주기 작업에서 자원·활성 Attempt를 보고하고 거부·취소 응답을 실행 슬롯에 전달한다.
     * 거부된 실행은 중단하고 취소 대상은 실행 종료 후 서버에 확인하도록 예약한다.
     * 통신 실패는 로그에 남기고 다음 주기의 Heartbeat를 유지한다.
     */
    private void report() {
        try { reportBeforeClaim(); }
        catch (IOException failure) {
            logger.log(Level.WARNING, "Heartbeat 처리에 실패했습니다. 다음 주기에 다시 시도합니다.", failure);
        }
    }

    /**
     * 주기 보고와 직렬화하여 이전 슬롯 보고가 새 보고를 뒤늦게 덮어쓰지 않게 한다.
     * 슬롯 보고 실패 시 claim을 진행하지 않도록 호출자에게 예외를 전달한다.
     */
    synchronized void reportBeforeClaim() throws IOException {
        try {
            Double cpuUsagePercent = null;
            Long memoryAvailableBytes = null;
            if (ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean os) {
                double load = os.getCpuLoad();
                if (load >= 0 && Double.isFinite(load)) { cpuUsagePercent = Math.min(load * 100, 100); }
                long available = os.getFreeMemorySize();
                if (available >= 0) { memoryAvailableBytes = available; }
            }
            WorkerExecutionSlot.Snapshot snapshot = workerExecutionSlot.snapshot();
            List<Long> reportedIds = snapshot.activeAttemptIds();
            JsonNode response = workerApiClient.heartbeat(workerId, reportedIds, cpuUsagePercent, memoryAvailableBytes,
                    snapshot.availableSlots());
            if (!connected) { connected = true; connectionGeneration++; }
            Set<Long> rejectedNow = new HashSet<>();
            for (String field : List.of("rejectedAttemptIds", "cancelAttemptIds")) {
                JsonNode ids = response.get(field);
                if (ids == null || !ids.isArray()) { throw new IOException("Heartbeat 응답의 Attempt 목록이 유효하지 않습니다."); }
                for (JsonNode id : ids) {
                    if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() < 1) {
                        throw new IOException("Heartbeat 응답의 Attempt 식별자가 유효하지 않습니다.");
                    }
                    if (field.equals("cancelAttemptIds")) workerExecutionSlot.cancelAndConfirm(id.longValue());
                    else if (reportedIds.contains(id.longValue())) {
                        rejectedNow.add(id.longValue());
                        if (!lastRejected.contains(id.longValue())) connectionGeneration++;
                        workerExecutionSlot.cancel(id.longValue());
                    }
                }
            }
            lastRejected = Set.copyOf(rejectedNow);
        } catch (InterruptedException failure) {
            connected = false;
            Thread.currentThread().interrupt();
            throw new IOException("Heartbeat 전송이 중단되었습니다.", failure);
        } catch (IOException | RuntimeException failure) {
            connected = false;
            if (failure instanceof IOException ioFailure) throw ioFailure;
            throw new IOException("Heartbeat 처리에 실패했습니다.", failure);
        }
    }

    /**
     * Heartbeat 스레드를 중단하고 종료를 기다리며 미종료와 인터럽트를 호출자에게 전달한다.
     */
    @Override public void close() {
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(10, TimeUnit.SECONDS)) { throw new IllegalStateException("Heartbeat 작업이 종료되지 않았습니다."); }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Heartbeat 종료 대기가 중단되었습니다.", failure);
        }
    }
}
