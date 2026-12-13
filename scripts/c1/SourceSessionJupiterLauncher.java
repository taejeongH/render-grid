package io.rendergrid.worker;

import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.launcher.EngineFilter.includeEngines;

/** 단순 메서드 호출 대신 캐시의 실제 Jupiter engine으로 발견·실행하는 TEST 전용 진입점이다. */
public final class SourceSessionJupiterLauncher {
    private static final AtomicBoolean failed = new AtomicBoolean();

    /** 첫 실패 뒤 아직 시작하지 않은 테스트를 차단한다. 실패를 성공으로 바꾸지는 않는다. */
    public static final class StopAfterFailure implements ExecutionCondition {
        @Override public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            return failed.get() ? ConditionEvaluationResult.disabled("첫 실패 이후 추가 실행 금지")
                    : ConditionEvaluationResult.enabled("실행 예산 안의 순차 시험");
        }
    }

    private static final class Result {
        final String method;
        String status = "NOT_EXECUTED";
        String exceptionType = "";
        long started;
        long nanos;
        Result(String method) { this.method = method; }
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        String run = args[1];
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!Files.exists(root.resolve("permit"))) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("소유 Job 관측 허가를 받지 못했습니다.");
            Thread.sleep(5);
        }
        if (!Files.readString(root.resolve("permit")).equals(run)) throw new IllegalStateException("소유 실행 표식이 다릅니다.");
        if (!System.getProperty("java.vendor").equals("Eclipse Adoptium")
                || !System.getProperty("java.runtime.version").equals("21.0.11+10-LTS"))
            throw new IllegalStateException("실제 실행된 Java runtime이 다릅니다.");

        Set<String> expected = new TreeSet<>();
        for (Method method : SourceSessionJUnitTest.class.getDeclaredMethods())
            if (method.isAnnotationPresent(Test.class)) expected.add(method.getName());
        if (expected.size() != 17) throw new AssertionError("고정한 JUnit 메서드 수가 다릅니다.");
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(SourceSessionJUnitTest.class))
                .filters(includeEngines("junit-jupiter"))
                .enableImplicitConfigurationParameters(false)
                .configurationParameter("junit.jupiter.execution.parallel.enabled", "false")
                .configurationParameter("junit.jupiter.extensions.autodetection.enabled", "true")
                .configurationParameter("junit.jupiter.tempdir.cleanup.mode.default", "ALWAYS")
                .build();
        var launcher = LauncherFactory.create();
        TestPlan plan = launcher.discover(request);
        Map<String, Result> results = new LinkedHashMap<>();
        Set<String> actual = new TreeSet<>();
        for (TestIdentifier parent : plan.getRoots()) {
            for (TestIdentifier id : plan.getDescendants(parent)) {
                if (!id.isTest()) continue;
                MethodSource method = (MethodSource) id.getSource().orElseThrow();
                if (!method.getClassName().equals(SourceSessionJUnitTest.class.getName())
                        || !actual.add(method.getMethodName()) || !id.getUniqueId().contains("[engine:junit-jupiter]"))
                    throw new AssertionError("JUnit discovery 식별자가 다르거나 중복됐습니다.");
                results.put(id.getUniqueId(), new Result(method.getMethodName()));
            }
        }
        if (results.size() != 17 || !actual.equals(expected)) throw new AssertionError("실제 Jupiter discovery가 17개 계약과 다릅니다.");
        Path xml = root.resolve("jupiter-results.xml");
        writeXml(xml, run, results);
        Instant startedAt = Instant.now();
        try {
            launcher.execute(plan, new TestExecutionListener() {
                @Override public void executionStarted(TestIdentifier id) {
                    Result result = results.get(id.getUniqueId());
                    if (result != null) { result.status = "STARTED"; result.started = System.nanoTime(); }
                }
                @Override public void executionSkipped(TestIdentifier id, String reason) {
                    Result result = results.get(id.getUniqueId());
                    if (result != null) result.status = "SKIPPED";
                }
                @Override public void executionFinished(TestIdentifier id, TestExecutionResult outcome) {
                    if (outcome.getStatus() != TestExecutionResult.Status.SUCCESSFUL) failed.set(true);
                    Result result = results.get(id.getUniqueId());
                    if (result != null) {
                        result.status = outcome.getStatus().name();
                        result.nanos = System.nanoTime() - result.started;
                        result.exceptionType = outcome.getThrowable().map(cause -> cause.getClass().getSimpleName()).orElse("");
                    }
                    // 상세 원인은 private stdout에만 남긴다. 공개 XML에는 유형만 기록한다.
                    outcome.getThrowable().ifPresent(cause -> cause.printStackTrace(System.err));
                    try { writeXml(xml, run, results); }
                    catch (Exception cause) { failed.set(true); throw new IllegalStateException("JUnit 결과 보존에 실패했습니다.", cause); }
                }
            });
        } finally { writeXml(xml, run, results); }
        Files.writeString(root.resolve("jupiter-finished.txt"), startedAt + "\n" + Instant.now());
        if (failed.get() || results.values().stream().anyMatch(result -> !result.status.equals("SUCCESSFUL")))
            throw new AssertionError("17개 실제 JUnit 실행이 모두 성공하지 않았습니다.");
    }

    private static void writeXml(Path path, String run, Map<String, Result> results) throws Exception {
        try (OutputStream stream = Files.newOutputStream(path)) {
            XMLStreamWriter xml = XMLOutputFactory.newFactory().createXMLStreamWriter(stream, "UTF-8");
            xml.writeStartDocument("UTF-8", "1.0");
            xml.writeStartElement("testsuite");
            xml.writeAttribute("name", "io.rendergrid.worker.SourceSessionJUnitTest");
            xml.writeAttribute("engine", "junit-jupiter");
            xml.writeAttribute("runId", run);
            xml.writeAttribute("tests", Integer.toString(results.size()));
            xml.writeAttribute("failures", Long.toString(results.values().stream().filter(r -> r.status.equals("FAILED")).count()));
            xml.writeAttribute("skipped", Long.toString(results.values().stream().filter(r -> r.status.equals("SKIPPED")).count()));
            xml.writeAttribute("runtimeVendor", System.getProperty("java.vendor"));
            xml.writeAttribute("runtimeVersion", System.getProperty("java.runtime.version"));
            xml.writeAttribute("provider", FileSystems.getDefault().provider().getClass().getName());
            xml.writeAttribute("osName", System.getProperty("os.name"));
            xml.writeAttribute("osVersion", System.getProperty("os.version"));
            for (var entry : results.entrySet()) {
                Result result = entry.getValue();
                xml.writeStartElement("testcase");
                xml.writeAttribute("name", result.method);
                xml.writeAttribute("uniqueId", entry.getKey());
                xml.writeAttribute("status", result.status);
                xml.writeAttribute("elapsedNanos", Long.toString(result.nanos));
                xml.writeAttribute("exceptionType", result.exceptionType);
                xml.writeEndElement();
            }
            xml.writeEndElement(); xml.writeEndDocument(); xml.close();
        }
    }
}
