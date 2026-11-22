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
import java.util.concurrent.ExecutionException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class BlenderExecution implements WorkerExecutionSlot.Execution {
    private final WorkerConfiguration workerConfiguration;
    private final WorkerApiClient workerApiClient;
    private final AssignedTask assignedTask;
    private final long workerId;
    private boolean cancelled;
    private Process process;
    private volatile boolean memoryScopeStopped = true;
    private Thread executionThread;
    private InputStream projectDownload;
    private final SubmissionRecovery submissionRecovery;
    private ResultJournal.Entry journalEntry;
    private volatile boolean submissionConfirmed;
    private volatile boolean successfulRenderResult;
    private volatile boolean submissionHeld;
    private List<ProcessHandle> processHandles = List.of();
    private final ResultJournal.Entry receipt;

    BlenderExecution(WorkerConfiguration workerConfiguration, WorkerApiClient workerApiClient, AssignedTask assignedTask, long workerId) {
        this(workerConfiguration, workerApiClient, assignedTask, workerId, null);
    }

    BlenderExecution(WorkerConfiguration workerConfiguration, WorkerApiClient workerApiClient, AssignedTask assignedTask,
                     long workerId, SubmissionRecovery submissionRecovery) {
        this(workerConfiguration, workerApiClient, assignedTask, workerId, submissionRecovery, null);
    }

    BlenderExecution(WorkerConfiguration workerConfiguration, WorkerApiClient workerApiClient, AssignedTask assignedTask,
                     long workerId, SubmissionRecovery submissionRecovery, ResultJournal.Entry receipt) {
        if (receipt != null && (!"ACK_CONFIRMED".equals(receipt.phase()) || submissionRecovery == null)) {
            throw new IllegalArgumentException("중앙 배정은 로컬 수신 확인 기록이 필요합니다.");
        }
        this.workerConfiguration = workerConfiguration;
        this.workerApiClient = workerApiClient;
        this.assignedTask = assignedTask;
        this.workerId = workerId;
        this.submissionRecovery = submissionRecovery;
        this.receipt = receipt;
    }

    /**
     * Attempt별 독립 공간에서 프로젝트 준비·시작 보고·단일 프레임 렌더·실행 보고·결과 제출을 수행한다.
     * 취소 시 프로세스 종료를 확인한 뒤 반환하며 실행 중인 동안에는 슬롯과 Heartbeat 대상이 유지된다.
     * 로그와 실행 관측 보고는 서로 실패해도 각각 시도하고 로컬 보고·결과는 전송 실패 후에도 남긴다.
     * 성공 결과의 업로드와 완료 확정은 별도 요청이며 서버가 최종 소유권과 파일을 검사한다.
     */
    @Override public void run() throws Exception {
        if (TestPerformanceEvents.enabled()) TestPerformanceEvents.record("preparation_begin", assignedTask.attemptId());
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
        BlenderMemoryScope memoryScope = null;
        MemoryUsage memoryUsage = null;
        try {
            synchronized (this) { if (cancelled) throw new InterruptedException("렌더링 시작 전에 취소되었습니다."); }
            directory = receipt != null ? submissionRecovery.journal().directory(receipt) : submissionRecovery == null
                    ? Files.createTempDirectory(workerConfiguration.workDirectory(), "attempt-" + assignedTask.attemptId() + "-")
                    : submissionRecovery.journal().createDirectory(assignedTask.attemptId());
            if (submissionRecovery != null) journalEntry = receipt != null ? receipt : submissionRecovery.journal().prepare(assignedTask, workerId, directory);
            // 미기동 ACK 기록이 재전달되면 이전 준비 파일이 남을 수 있다. 자격과 결과 경로는 유지하고 준비 공간만 새로 만든다.
            Path preparation = receipt == null ? directory : Files.createTempDirectory(directory, "preparation-");
            log = Files.createFile(preparation.resolve("blender.log"));
            Path archive = preparation.resolve("archive.zip");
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
            Path projectRoot = preparation.resolve("project");
            Path blendFile = ProjectWorkspace.extract(archive, projectRoot, assignedTask.blendFile());
            Path script = preparation.resolve("render.py");
            try (InputStream input = BlenderExecution.class.getResourceAsStream("/render/render.py")) {
                if (input == null) throw new IOException("Blender 실행 스크립트를 찾을 수 없습니다.");
                Files.copy(input, script);
            }
            Path output = receipt == null ? Files.createDirectory(directory.resolve("output"))
                    : Files.createDirectories(directory.resolve("output"));
            Path result = directory.resolve("execution.json");
            // 준비 작업 후 시작 권한을 확인받는다. 시작 거부 시 Blender를 기동하지 않는다.
            if (TestPerformanceEvents.enabled()) TestPerformanceEvents.record("preparation_end", assignedTask.attemptId());
            workerApiClient.start(assignedTask.attemptId(), workerId);
            if (TestPerformanceEvents.enabled()) TestPerformanceEvents.record("start_authorized", assignedTask.attemptId());
            phase = "BLENDER_START_FAILED";
            if (!BlenderExecutable.isAvailable(workerConfiguration.blenderExecutable())) {
                phase = "BLENDER_EXECUTABLE_INVALID";
                throw new IOException("Blender 실행 파일이 없거나 실행 권한이 없습니다.");
            }
            List<String> command = List.of(workerConfiguration.blenderExecutable(), "--background", "--factory-startup",
                    "--disable-autoexec", "--python-exit-code", "20", "--python", script.toString(), "--",
                    blendFile.toString(), projectRoot.toString(), assignedTask.sceneName(), Integer.toString(assignedTask.frameNumber()),
                    output.toString(), result.toString());
            if (workerConfiguration.memoryConfiguration() != null) {
                memoryScope = createMemoryScope();
                memoryScopeStopped = false;
                command = memoryScope.command(command, preparation);
            }
            synchronized (this) {
                if (cancelled) throw new InterruptedException("Blender 실행이 취소되었습니다.");
                // 프로세스 생성 직전 의도를 기록한다. 생성 후 PID 기록 전 중단되면 종료를 추정하지 않는다.
                if (journalEntry != null) journalEntry = submissionRecovery.journal().launch(journalEntry, null);
                process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
                if (journalEntry != null) journalEntry = submissionRecovery.journal().launch(journalEntry, process);
            }
            phase = "RENDER_ERROR";
            exitCode = process.waitFor();
            // 구조화 진단과 종료 코드를 함께 확인해 스크립트 실패와 프로세스 실패를 보존한다.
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
            // 부모와 조회 가능한 자식 프로세스의 종료를 확인한 뒤 보고를 마치고 반환한다.
            Process active;
            synchronized (this) {
                active = process;
                if (active != null) {
                    var handles = new ArrayList<>(active.descendants().toList());
                    handles.add(active.toHandle());
                    processHandles = List.copyOf(handles);
                }
            }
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
            // 자식 프로세스도 실제 종료를 확인한 뒤에만 슬롯을 반환한다.
            for (ProcessHandle handle : processHandles) {
                if (handle.isAlive()) handle.destroyForcibly();
                boolean stopped = false;
                while (!stopped) {
                    try { handle.onExit().get(); stopped = true; }
                    catch (InterruptedException failure) { interrupted = true; }
                    catch (ExecutionException failure) { throw new IOException("Blender 하위 프로세스 종료 확인에 실패했습니다.", failure); }
                }
            }
        }
        Exception memoryObservationFailure = null;
        if (memoryScope != null) {
            // 커널 증거는 그룹을 삭제하기 전에 보존한다. 취소를 OOM 실패로 바꾸지 않는다.
            try {
                memoryScope.stopAndAwait();
                memoryScopeStopped = true;
            } catch (IOException | RuntimeException failure) {
                if (executionFailure != null) failure.addSuppressed(executionFailure);
                throw failure;
            }
            // 종료 확인 이후의 진단·정리 실패는 보고를 계속하되 원인과 정리 실패를 모두 호출자에게 남긴다.
            try { memoryUsage = memoryScope.readMemoryUsage(); }
            catch (IOException | RuntimeException failure) { memoryObservationFailure = failure; }
            try { memoryScope.close(); }
            catch (IOException | RuntimeException failure) {
                if (memoryObservationFailure == null) memoryObservationFailure = failure;
                else memoryObservationFailure.addSuppressed(failure);
            }
            if (memoryUsage != null && memoryUsage.limitExceeded() && !isCancelled() && !interrupted) {
                reason = "MEMORY_LIMIT_EXCEEDED";
                message = "Blender가 설정된 메모리 상한을 초과하여 종료되었습니다.";
                executionFailure = new IOException(message, executionFailure);
            }
        }
        ExecutionReport report = new ExecutionReport(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), exitCode,
                reason, message == null ? null : message.substring(0, Math.min(message.length(), 16384)), memoryUsage);
        // 보고 실패 시 원인과 로컬 결과를 보존한다. 실패 전이는 관측 정보·로그 전송 후 요청한다.
        Exception reportingFailure = memoryObservationFailure;
        // 진단 보고보다 먼저 성공 파일을 게시해 로그 전송 중 재시작되어도 재발견한다.
        if (submissionRecovery != null && journalEntry != null && executionFailure == null && reason == null
                && Integer.valueOf(0).equals(exitCode) && !interrupted) {
            successfulRenderResult = true;
            try {
                journalEntry = submissionRecovery.journal().ready(journalEntry,
                        Files.isRegularFile(directory.resolve("output/result.png")) ? "PNG" : "EXR");
            } catch (IOException failure) {
                if (reportingFailure == null) reportingFailure = failure;
                else reportingFailure.addSuppressed(failure);
            }
        }
        try { if (directory != null) Files.writeString(directory.resolve("report.json"), JsonMapper.builder().build().writeValueAsString(report)); }
        catch (IOException failure) {
            if (reportingFailure == null) reportingFailure = failure;
            else reportingFailure.addSuppressed(failure);
        }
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
            // 취소·인터럽트를 렌더 실패로 보내 자동 재시도 예산을 소비하지 않게 한다.
            try { workerApiClient.fail(assignedTask.attemptId(), workerId, report); }
            catch (Exception failure) {
                if (reportingFailure == null) reportingFailure = failure;
                else reportingFailure.addSuppressed(failure);
            }
        }
        if (executionFailure == null && reason == null && Integer.valueOf(0).equals(exitCode) && !interrupted && !isCancelled()) {
            // 관측 보고 전송의 성공 여부와 별개로 실제 성공 출력의 제출을 시도한다.
            try {
                Path png = directory.resolve("output/result.png");
                boolean isPng = Files.isRegularFile(png);
                Path output = isPng ? png : directory.resolve("output/result.exr");
                if (submissionRecovery == null) {
                    workerApiClient.uploadOutput(assignedTask.attemptId(), workerId, output);
                    workerApiClient.complete(assignedTask.attemptId(), workerId, isPng ? "PNG" : "EXR");
                } else {
                    if (!"PENDING".equals(journalEntry.phase())) throw new IOException("결과 복구 기록이 게시되지 않았습니다.");
                    submissionRecovery.submit(journalEntry, this::isCancelled);
                    submissionConfirmed = true;
                }
            } catch (Exception failure) {
                if (failure instanceof SubmissionHeldException) submissionHeld = true;
                if (reportingFailure == null) reportingFailure = failure;
                else reportingFailure.addSuppressed(failure);
            }
        }
        if (submissionRecovery != null && journalEntry != null && !"PENDING".equals(journalEntry.phase()) && isStopped()) {
            try {
                journalEntry = submissionRecovery.journal().stopped(journalEntry);
                workerApiClient.stopped(journalEntry);
                journalEntry = submissionRecovery.journal().confirmedStop(journalEntry);
            } catch (Exception failure) {
                if (reportingFailure == null) reportingFailure = failure;
                else reportingFailure.addSuppressed(failure);
            }
        }
        synchronized (this) { executionThread = null; }
        if (interrupted) Thread.currentThread().interrupt();
        if (executionFailure != null) {
            if (reportingFailure != null) executionFailure.addSuppressed(reportingFailure);
            throw executionFailure;
        }
        if (reportingFailure != null) throw reportingFailure;
    }

    /** 실행 준비와 기동 사이의 자원 생성 경계를 한곳에 둔다. */
    BlenderMemoryScope createMemoryScope() throws IOException {
        return BlenderMemoryScope.create(workerConfiguration.memoryConfiguration(),
                "attempt-" + assignedTask.attemptId() + "-" + UUID.randomUUID());
    }

    /**
     * 원인 체인의 ZIP·프로젝트 검증 오류를 찾아 자동 재시도하지 않을 입력 실패로 분류한다.
     */
    private boolean isInvalidProject(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InvalidProjectException || cause instanceof ZipException) return true;
        }
        return false;
    }

    /**
     * Heartbeat 스레드가 요청한 취소를 렌더·보고 스레드가 같은 동기화 경계에서 확인한다.
     */
    private synchronized boolean isCancelled() { return cancelled; }

    @Override public synchronized boolean isStopped() {
        return memoryScopeStopped && (process == null || !process.isAlive()) && processHandles.stream().noneMatch(ProcessHandle::isAlive);
    }

    @Override public boolean hasPendingSubmission() {
        return submissionRecovery != null && successfulRenderResult && !submissionConfirmed && !submissionHeld;
    }

    /**
     * 실행 큐에서 run 종료 후 실제 부모 프로세스가 살아 있지 않은지 확인하고 중단을 보고한다.
     * 일반 실행 보고가 실패한 경우에도 이 확인 요청은 별도로 시도한다.
     */
    @Override public void confirmCancellation() throws IOException, InterruptedException {
        synchronized (this) {
            if (process != null && process.isAlive()) {
                throw new IllegalStateException("Blender 프로세스 종료가 확인되지 않았습니다.");
            }
        }
        // 실행 큐가 run 종료 뒤 호출하며 일반 보고 실패와 독립적으로 확인한다.
        String disposition = workerApiClient.cancelled(assignedTask.attemptId(), workerId);
        if (disposition != null && submissionRecovery != null && journalEntry != null) {
            submissionRecovery.confirmCancellation(journalEntry, disposition);
            submissionConfirmed = true;
        }
    }

    /**
     * 시작 전 취소도 기억하고 실행 스레드 인터럽트와 다운로드 스트림 닫기로 준비·대기를 중단한다.
     * 실제 프로세스 종료와 슬롯 반환은 run의 정리 경로에서 수행한다.
     */
    @Override public synchronized void cancel() {
        cancelled = true;
        if (executionThread != null) executionThread.interrupt();
        if (projectDownload != null) {
            try { projectDownload.close(); }
            catch (IOException failure) { throw new UncheckedIOException("프로젝트 다운로드 중단에 실패했습니다.", failure); }
        }
    }
}
