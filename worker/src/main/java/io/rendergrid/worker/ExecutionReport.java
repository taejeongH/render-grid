package io.rendergrid.worker;

public record ExecutionReport(long durationMillis, Integer exitCode, String failureReason, String errorMessage) {}
