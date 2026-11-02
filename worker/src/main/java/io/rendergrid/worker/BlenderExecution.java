package io.rendergrid.worker;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class BlenderExecution implements WorkerExecutionSlot.Execution {
    private final WorkerConfiguration workerConfiguration;
    private final WorkerApiClient workerApiClient;
    private final AssignedTask assignedTask;
    private final long workerId;
    private boolean cancelled;
    private Process process;
    private Thread executionThread;
    private InputStream projectDownload;

    BlenderExecution(WorkerConfiguration workerConfiguration, WorkerApiClient workerApiClient, AssignedTask assignedTask, long workerId) {
        this.workerConfiguration = workerConfiguration;
        this.workerApiClient = workerApiClient;
        this.assignedTask = assignedTask;
        this.workerId = workerId;
    }

    @Override public void run() throws Exception {
        synchronized (this) {
            executionThread = Thread.currentThread();
        }
        long started = System.nanoTime();
        Path directory = null;
        Path log = null;
        Integer exitCode = null;
        String reason = null;
        String message = null;
        Exception executionFailure = null;
        boolean interrupted = false;
        String phase = "PROJECT_PREPARATION_FAILED";
        try {
            synchronized (this) { if (cancelled) throw new InterruptedException("렌더링 시작 전에 취소되었습니다."); }
            directory = Files.createTempDirectory(workerConfiguration.workDirectory(), "attempt-" + assignedTask.attemptId() + "-");
            log = Files.createFile(directory.resolve("blender.log"));
            Path archive = directory.resolve("archive.zip");
            try (InputStream input = workerApiClient.openProject(assignedTask.projectId());
                 OutputStream output = Files.newOutputStream(archive)) {
                synchronized (this) {
                    if (cancelled) throw new InterruptedException("프로젝트 다운로드가 취소되었습니다.");
                    projectDownload = input;
                }
                ProjectWorkspace.copy(input, output, ProjectWorkspace.MAX_ARCHIVE_BYTES, null);
            } finally {
                synchronized (this) { projectDownload = null; }
            }
            Path projectRoot = directory.resolve("project");
            Path blendFile = ProjectWorkspace.extract(archive, projectRoot, assignedTask.blendFile());
            Path script = directory.resolve("render.py");
            try (InputStream input = BlenderExecution.class.getResourceAsStream("/render/render.py")) {
                if (input == null) throw new IOException("Blender 실행 스크립트를 찾을 수 없습니다.");
                Files.copy(input, script);
            }
            Path output = Files.createDirectory(directory.resolve("output"));
            Path result = directory.resolve("execution.json");
            workerApiClient.start(assignedTask.attemptId(), workerId);
            phase = "BLENDER_START_FAILED";
            if (!BlenderExecutable.isAvailable(workerConfiguration.blenderExecutable())) {
                phase = "BLENDER_EXECUTABLE_INVALID";
                throw new IOException("Blender 실행 파일이 없거나 실행 권한이 없습니다.");
            }
            synchronized (this) {
                if (cancelled) throw new InterruptedException("Blender 실행이 취소되었습니다.");
                process = new ProcessBuilder(workerConfiguration.blenderExecutable(), "--background", "--factory-startup",
                        "--disable-autoexec", "--python-exit-code", "20", "--python", script.toString(), "--",
                        blendFile.toString(), projectRoot.toString(), assignedTask.sceneName(), Integer.toString(assignedTask.frameNumber()),
                        output.toString(), result.toString()).directory(directory.toFile()).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
            }
            phase = "RENDER_ERROR";
            exitCode = process.waitFor();
            if (Files.isRegularFile(result)) {
                JsonNode response = JsonMapper.builder().build().readTree(result.toFile());
                JsonNode failureReason = response.get("failureReason");
                JsonNode errorMessage = response.get("errorMessage");
                if (failureReason == null || errorMessage == null) throw new IOException("Blender 실행 결과 정보가 유효하지 않습니다.");
                reason = failureReason.isNull() ? null : failureReason.stringValue();
                message = errorMessage.isNull() ? null : errorMessage.stringValue();
            } else {
                throw new IOException("Blender 실행 결과 보고 파일이 없습니다.");
            }
            if (exitCode != 0 && reason == null) {
                reason = "RENDER_ERROR";
                message = "Blender가 비정상 종료되었습니다. 종료 코드: " + exitCode;
            }
        } catch (Exception failure) {
            executionFailure = failure;
            boolean interruptFlag = Thread.interrupted();
            interrupted = failure instanceof InterruptedException || interruptFlag;
            reason = interrupted ? "EXECUTION_INTERRUPTED" : isInvalidProject(failure) ? "PROJECT_INVALID" : phase;
            message = failure.toString();
            StringWriter details = new StringWriter();
            failure.printStackTrace(new PrintWriter(details));
            try { if (log != null) Files.writeString(log, details.toString(), StandardOpenOption.APPEND); }
            catch (IOException logFailure) { failure.addSuppressed(logFailure); }
        } finally {
            // 프로세스가 실제로 종료된 뒤에만 실행 슬롯을 반환한다.
            Process active;
            synchronized (this) { active = process; executionThread = null; }
            if (active != null && active.isAlive()) {
                active.descendants().forEach(ProcessHandle::destroyForcibly);
                active.destroyForcibly();
                boolean stopped = false;
                while (!stopped) {
                    try { active.waitFor(); stopped = true; }
                    catch (InterruptedException failure) { interrupted = true; }
                }
                exitCode = active.exitValue();
            }
        }
        ExecutionReport report = new ExecutionReport(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), exitCode,
                reason, message == null ? null : message.substring(0, Math.min(message.length(), 16384)));
        // 보고 실패 시 원인과 로컬 결과를 보존한다. 실패 전이는 관측 정보·로그 전송 후 요청한다.
        Exception reportingFailure = null;
        try { if (directory != null) Files.writeString(directory.resolve("report.json"), JsonMapper.builder().build().writeValueAsString(report)); }
        catch (IOException failure) { reportingFailure = failure; }
        try { if (log != null) workerApiClient.uploadLog(assignedTask.attemptId(), workerId, log); }
        catch (Exception failure) {
            if (reportingFailure == null) reportingFailure = failure;
            else reportingFailure.addSuppressed(failure);
        }
        try { workerApiClient.report(assignedTask.attemptId(), workerId, report); }
        catch (Exception failure) {
            if (reportingFailure == null) reportingFailure = failure;
            else reportingFailure.addSuppressed(failure);
        }
        if (reason != null && !isCancelled() && !interrupted && !"EXECUTION_INTERRUPTED".equals(reason)) {
            try { workerApiClient.fail(assignedTask.attemptId(), workerId, report); }
            catch (Exception failure) {
                if (reportingFailure == null) reportingFailure = failure;
                else reportingFailure.addSuppressed(failure);
            }
        }
        if (executionFailure == null && reason == null && Integer.valueOf(0).equals(exitCode) && !interrupted && !isCancelled()) {
            try {
                Path png = directory.resolve("output/result.png");
                boolean isPng = Files.isRegularFile(png);
                Path output = isPng ? png : directory.resolve("output/result.exr");
                workerApiClient.uploadOutput(assignedTask.attemptId(), workerId, output);
                workerApiClient.complete(assignedTask.attemptId(), workerId, isPng ? "PNG" : "EXR");
            } catch (Exception failure) {
                if (reportingFailure == null) reportingFailure = failure;
                else reportingFailure.addSuppressed(failure);
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (executionFailure != null) {
            if (reportingFailure != null) executionFailure.addSuppressed(reportingFailure);
            throw executionFailure;
        }
        if (reportingFailure != null) throw reportingFailure;
    }

    private boolean isInvalidProject(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InvalidProjectException || cause instanceof ZipException) return true;
        }
        return false;
    }

    private synchronized boolean isCancelled() { return cancelled; }

    @Override public void confirmCancellation() throws IOException, InterruptedException {
        synchronized (this) {
            if (process != null && process.isAlive()) {
                throw new IllegalStateException("Blender 프로세스 종료가 확인되지 않았습니다.");
            }
        }
        // 실행 큐가 run 종료 뒤 호출하며 일반 보고 실패와 독립적으로 확인한다.
        workerApiClient.cancelled(assignedTask.attemptId(), workerId);
    }

    @Override public synchronized void cancel() {
        cancelled = true;
        if (executionThread != null) executionThread.interrupt();
        if (projectDownload != null) {
            try { projectDownload.close(); }
            catch (IOException failure) { throw new UncheckedIOException("프로젝트 다운로드 중단에 실패했습니다.", failure); }
        }
    }
}
