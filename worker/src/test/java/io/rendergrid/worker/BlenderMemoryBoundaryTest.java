package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** cgroup 파일의 실패를 주입한다. 커널 격리 자체는 별도 실제 Linux 검증으로 구분한다. */
class BlenderMemoryBoundaryTest {
    @TempDir Path root;
    enum Fault { LAUNCHER, START, CANCEL, EVENTS, PEAK, DELETE, RUNNING, GROUP_EVENTS, KILL, EVENTS_DELETE, NO_BLENDER_PID, BAD_METRICS, OOM_DELETE }

    @Test void launcherFailureStillReportsAndConfirmsNeverStartedJournal() throws Exception { verify(Fault.LAUNCHER, false); }
    @Test void startFailureStillReportsAndConfirmsLaunchIntentWithoutPid() throws Exception { verify(Fault.START, false); }
    @Test void cancellationImmediatelyBeforeStartReturnsSlotWithoutReportingFailure() throws Exception { verify(Fault.CANCEL, false); }
    @Test void missingEventsAfterStartFailureDoesNotHoldStoppedSlot() throws Exception { verify(Fault.EVENTS, false); }
    @Test void missingPeakAfterStartFailureDoesNotHoldStoppedSlot() throws Exception { verify(Fault.PEAK, false); }
    @Test void deleteFailureDoesNotSkipFailureReportOrStopConfirmation() throws Exception { verify(Fault.DELETE, false); }
    @Test void missingEventsAfterSuccessfulRenderDoesNotDiscardResult() throws Exception { verify(Fault.EVENTS, true); }
    @Test void missingPeakAfterSuccessfulRenderDoesNotDiscardResult() throws Exception { verify(Fault.PEAK, true); }
    @Test void deleteFailureAfterSuccessfulRenderDoesNotDiscardResult() throws Exception { verify(Fault.DELETE, true); }
    @Test void unconfirmedGroupKeepsSlotAndLaunchJournalWithoutStopConfirmation() throws Exception { verify(Fault.RUNNING, false); }

    @Test void unreadableGroupStateKeepsSlotEvenWithoutParentPid() throws Exception { verify(Fault.GROUP_EVENTS, false); }
    @Test void killFailureKeepsSlotAndDoesNotDeleteLiveGroup() throws Exception { verify(Fault.KILL, false); }
    @Test void metricsAndDeleteFailuresRemainInSuppressedChain() throws Exception { verify(Fault.EVENTS_DELETE, false); }

    @Test void launcherExitWithoutBlenderResultStillReportsAndConfirmsStop() throws Exception { verify(Fault.NO_BLENDER_PID, false); }
    @Test void malformedMetricsDoNotHoldStoppedSlot() throws Exception { verify(Fault.BAD_METRICS, false); }

    @Test void centralReceiptStartFailureConfirmsStopWithoutReusingAcknowledgedExecution() throws Exception { verify(Fault.START, false, true); }
    @Test void centralReceiptMetricsFailureStillSubmitsSuccessfulResult() throws Exception { verify(Fault.EVENTS, true, true); }

    @Test void confirmedOomIsReportedEvenWhenEmptyGroupDeletionFails() throws Exception { verify(Fault.OOM_DELETE, false); }

    private void verify(Fault fault, boolean successfulRender) throws Exception { verify(fault, successfulRender, false); }

    private void verify(Fault fault, boolean successfulRender, boolean central) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("worker"));
        Path group = Files.createDirectory(root.resolve("group"));
        Files.writeString(group.resolve("cgroup.procs"), "");
        Files.writeString(group.resolve("cgroup.events"), "populated 0\nfrozen 0\n");
        Files.writeString(group.resolve("memory.events.local"), "oom 0\noom_kill 0\n");
        Files.writeString(group.resolve("memory.peak"), "100");
        Files.writeString(group.resolve("cgroup.kill"), "0");
        if (fault == Fault.EVENTS || fault == Fault.EVENTS_DELETE) Files.delete(group.resolve("memory.events.local"));
        if (fault == Fault.OOM_DELETE) Files.writeString(group.resolve("memory.events.local"), "oom 1\noom_kill 1\n");
        if (fault == Fault.BAD_METRICS) Files.writeString(group.resolve("memory.peak"), "invalid");
        if (fault == Fault.PEAK) Files.delete(group.resolve("memory.peak"));
        if (fault == Fault.RUNNING || fault == Fault.KILL) {
            Files.writeString(group.resolve("cgroup.procs"), "123\n");
            Files.writeString(group.resolve("cgroup.events"), "populated 1\n");
        }
        if (fault == Fault.GROUP_EVENTS) Files.delete(group.resolve("cgroup.events"));
        if (fault == Fault.KILL) {
            Files.delete(group.resolve("cgroup.kill"));
            Files.createDirectory(group.resolve("cgroup.kill"));
        }
        List<String> requests = new CopyOnWriteArrayList<>();
        List<JsonNode> reports = new CopyOnWriteArrayList<>();
        byte[] archive;
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("scene.blend")); zip.write(new byte[]{1}); zip.closeEntry();
        }
        archive = bytes.toByteArray();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                String path = exchange.getRequestURI().getPath();
                requests.add(path);
                byte[] body = exchange.getRequestBody().readAllBytes();
                if (path.endsWith("/execution")) reports.add(JsonMapper.builder().build().readTree(body));
                byte[] response = path.endsWith("/archive") ? archive : path.endsWith("/candidate/check")
                        ? "{\"status\":\"NORMAL\"}".getBytes() : path.endsWith("/complete")
                        ? "{\"status\":\"COMPLETED\"}".getBytes() : null;
                int status = response != null ? 200 : path.endsWith("/output") ? 201 : 204;
                exchange.sendResponseHeaders(status, response == null ? -1 : response.length);
                if (response != null) exchange.getResponseBody().write(response);
            } finally { exchange.close(); }
        });
        server.start();
        Path java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        Path testClasses = Path.of(RenderedFrame.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var configuration = new WorkerConfiguration("test", URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                workspace, java.toString(), "token", Duration.ofSeconds(10), Duration.ofSeconds(2),
                new WorkerMemoryConfiguration(root.toAbsolutePath(), 1024, 1024));
        boolean[] closed = {false};
        Runnable[] beforeStart = {() -> {}};
        BlenderMemoryScope scope = new BlenderMemoryScope(group, 1024) {
            @Override List<String> command(List<String> command, Path preparation) throws IOException {
                if (fault == Fault.LAUNCHER) return super.command(command, Files.createFile(preparation.resolve("blocked")));
                if (fault == Fault.CANCEL) beforeStart[0].run();
                if (fault == Fault.OOM_DELETE) return List.of(java.toString(), "-cp", testClasses.toString(), RenderedFrame.class.getName(), "--oom");
                if (fault == Fault.NO_BLENDER_PID) return List.of(java.toString(), "-cp", testClasses.toString(), RenderedFrame.class.getName());
                if (!successfulRender) return List.of(root.resolve("missing-executable").toString());
                return List.of(java.toString(), "-cp", testClasses.toString(),
                        RenderedFrame.class.getName(), command.getLast(), command.get(command.size() - 2));
            }
            @Override public void close() throws IOException {
                closed[0] = true;
                if (fault == Fault.DELETE || fault == Fault.EVENTS_DELETE || fault == Fault.OOM_DELETE) throw new IOException("cgroup 삭제 실패 주입");
                try (var files = Files.list(group)) {
                    for (Path file : files.toList()) Files.delete(file);
                }
                super.close();
            }
        };
        try (var client = new WorkerApiClient(configuration); var slot = new WorkerExecutionSlot()) {
            var recovery = new SubmissionRecovery(workspace, client, SubmissionConfiguration.fromEnvironment(Map.of()));
            var task = new AssignedTask(1, 2, 1, "scene.blend", "Scene", 1, "CYCLES", "CPU", "a".repeat(43), "b".repeat(64), 1);
            ResultJournal.Entry receipt = central ? recovery.journal().acknowledged(recovery.journal().receive(
                    new ReceivedTask(1, 2, Instant.now().plusSeconds(60), 1, "scene.blend", "Scene", 1, "CYCLES", "CPU", "b".repeat(64), 1), 1)) : null;
            var execution = new BlenderExecution(configuration, client, receipt == null ? task : receipt.task(), 1, recovery, receipt) {
                @Override BlenderMemoryScope createMemoryScope() { return scope; }
            };
            beforeStart[0] = execution::cancel;
            var failure = assertThrows(ExecutionException.class, () -> slot.submit(2, execution).toCompletableFuture().get(15, TimeUnit.SECONDS));
            assertNotNull(failure.getCause());
            if (fault == Fault.RUNNING || fault == Fault.GROUP_EVENTS || fault == Fault.KILL) {
                assertEquals(0, slot.availableSlots());
                assertFalse(execution.isStopped());
                assertFalse(closed[0]);
                assertEquals("RENDERING", recovery.journal().entries().getFirst().phase());
                assertNull(recovery.journal().entries().getFirst().processId());
                assertTrue(reports.isEmpty());
                assertFalse(requests.stream().anyMatch(path -> path.endsWith("/candidate/stopped")));
                return;
            }
            assertEquals(1, slot.availableSlots(), "실제 종료가 확인된 실행은 관측 실패 때문에 슬롯을 잃으면 안 됩니다.");
            assertTrue(execution.isStopped());
            assertTrue(closed[0]);
            assertEquals(fault == Fault.DELETE || fault == Fault.EVENTS_DELETE || fault == Fault.OOM_DELETE, Files.exists(group));
            if (fault == Fault.EVENTS_DELETE) {
                Throwable observationFailure = failure.getCause().getSuppressed()[0];
                assertInstanceOf(IOException.class, observationFailure);
                assertEquals("cgroup 삭제 실패 주입", observationFailure.getSuppressed()[0].getMessage());
            }
            assertEquals(1, reports.size());
            String reason = fault == Fault.OOM_DELETE ? "MEMORY_LIMIT_EXCEEDED" : fault == Fault.CANCEL ? "EXECUTION_INTERRUPTED" : successfulRender ? null : fault == Fault.NO_BLENDER_PID ? "RENDER_ERROR" : "BLENDER_START_FAILED";
            assertEquals(reason, reports.getFirst().get("failureReason").isNull() ? null : reports.getFirst().get("failureReason").stringValue());
            assertEquals(!successfulRender && fault != Fault.CANCEL, requests.stream().anyMatch(path -> path.endsWith("/fail")));
            if (successfulRender) {
                assertTrue(requests.stream().anyMatch(path -> path.endsWith("/complete")));
                assertFalse(execution.hasPendingSubmission());
            } else {
                assertTrue(requests.stream().anyMatch(path -> path.endsWith("/candidate/stopped")));
                assertEquals("STOP_CONFIRMED", recovery.journal().entries().getFirst().phase());
                assertNull(recovery.journal().entries().getFirst().processId());
            }
        } finally { server.stop(0); }
    }

    /** Blender 대신 성공 파일만 생성하며 테스트의 프로세스 시작·종료와 보고 흐름을 검증한다. */
    public static class RenderedFrame {
        public static void main(String[] args) throws Exception {
            if (args.length == 0) System.exit(127);
            if ("--oom".equals(args[0])) System.exit(137);
            Files.writeString(Path.of(args[0]), "{\"failureReason\":null,\"errorMessage\":null}");
            Files.write(Path.of(args[1]).resolve("result.png"), new byte[]{1, 2, 3});
        }
    }
}
