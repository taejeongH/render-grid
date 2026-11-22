package io.rendergrid.worker;

public record ExecutionReport(long durationMillis, Integer exitCode, String failureReason, String errorMessage,
                              MemoryUsage memoryUsage) {
    public ExecutionReport(long durationMillis, Integer exitCode, String failureReason, String errorMessage) {
        this(durationMillis, exitCode, failureReason, errorMessage, null);
    }
}
