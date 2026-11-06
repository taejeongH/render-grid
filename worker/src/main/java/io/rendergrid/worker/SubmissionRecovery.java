package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/** 정상 제출과 만료 후보 제출을 분리하고 프로세스 재시작 때 저널을 복구한다. */
final class SubmissionRecovery {
    private static final Logger logger = Logger.getLogger(SubmissionRecovery.class.getName());
    private final ResultJournal resultJournal;
    private final WorkerApiClient workerApiClient;
    private final SubmissionConfiguration submissionConfiguration;
    private final SubmissionRetry submissionRetry;

    SubmissionRecovery(Path workDirectory, WorkerApiClient workerApiClient, SubmissionConfiguration submissionConfiguration) throws IOException {
        this(workDirectory, workerApiClient, submissionConfiguration, delay -> TimeUnit.NANOSECONDS.sleep(delay.toNanos()));
    }

    SubmissionRecovery(Path workDirectory, WorkerApiClient workerApiClient, SubmissionConfiguration submissionConfiguration,
                       SubmissionRetry.Sleeper sleeper) throws IOException {
        this.resultJournal = new ResultJournal(workDirectory);
        this.workerApiClient = workerApiClient;
        this.submissionConfiguration = submissionConfiguration;
        this.submissionRetry = new SubmissionRetry(submissionConfiguration.retryPolicy(), System::nanoTime,
                () -> ThreadLocalRandom.current().nextDouble(), sleeper);
    }

    ResultJournal journal() { return resultJournal; }
    boolean hasPendingResults() throws IOException {
        return resultJournal.entries().stream().anyMatch(entry -> "PENDING".equals(entry.phase()));
    }

    /** 정상 권한 거부 시 별도 후보 심사로 전환하며 모든 파일 삭제는 확정 응답 뒤에만 한다. */
    void submit(ResultJournal.Entry entry, BooleanSupplier cancelled) throws IOException, InterruptedException {
        resultJournal.verify(entry);
        Round round = new Round(cancelled);
        submissionRetry.run(() -> {
            round.request(() -> { workerApiClient.stopped(entry); return null; });
            String decision = round.request(() -> workerApiClient.candidate(entry, "check"));
            if ("NORMAL".equals(decision)) {
                try {
                    round.request(() -> { workerApiClient.uploadOutput(entry.task().attemptId(), entry.workerId(), resultJournal.output(entry)); return null; });
                    round.request(() -> { workerApiClient.complete(entry.task().attemptId(), entry.workerId(), entry.fileFormat()); return null; });
                    decision = "ACCEPTED";
                } catch (WorkerApiException failure) {
                    if (failure.statusCode() != 409) throw failure;
                    decision = round.request(() -> workerApiClient.candidate(entry, "check"));
                    if ("NORMAL".equals(decision)) throw failure;
                }
            }
            if ("UPLOAD".equals(decision)) {
                try {
                    round.request(() -> { workerApiClient.uploadCandidate(entry, resultJournal.output(entry)); return null; });
                    decision = round.request(() -> workerApiClient.candidate(entry, "adopt"));
                } catch (WorkerApiException failure) {
                    if (failure.statusCode() != 409) throw failure;
                    decision = round.request(() -> workerApiClient.candidate(entry, "check"));
                    if ("UPLOAD".equals(decision) || "NORMAL".equals(decision)) throw failure;
                }
            }
            if (!List.of("ACCEPTED", "CANCELLED", "ROUND_CHANGED", "ALREADY_COMPLETED").contains(decision)) {
                throw new IOException("결과 후보 처리가 확정되지 않았습니다.");
            }
        }, cancelled);
        resultJournal.discard(entry);
    }

    @FunctionalInterface private interface Request<T> { T send() throws IOException, InterruptedException; }

    /** 심사와 업로드 및 완료를 합해 한 라운드에서 보내는 전체 HTTP 요청 수를 제한한다. */
    private final class Round {
        private final long started = System.nanoTime();
        private final BooleanSupplier cancelled;
        private int requests;
        Round(BooleanSupplier cancelled) { this.cancelled = cancelled; }
        <T> T request(Request<T> request) throws IOException, InterruptedException {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedException("결과 제출이 중단되었습니다.");
            if (requests >= submissionConfiguration.retryPolicy().maxAttempts()
                    || System.nanoTime() - started >= submissionConfiguration.retryPolicy().maxElapsed().toNanos()) {
                throw new SubmissionRetry.LimitExceededException();
            }
            requests++;
            return request.send();
        }
    }

    /** 기동 또는 실패 후 처음 성공한 재연결에서만 호출하며 주기마다 새 제출 라운드를 만들지 않는다. */
    boolean recover() throws IOException, InterruptedException {
        boolean safeToClaim = true;
        for (ResultJournal.Entry entry : resultJournal.entries()) {
            try {
                if ("PENDING".equals(entry.phase())) submit(entry, () -> false);
                else {
                    ensureStopped(entry);
                    var recovered = resultJournal.recoverReady(entry);
                    if (recovered.isPresent()) {
                        submit(recovered.get(), () -> false);
                        continue;
                    }
                    if ("STOP_CONFIRMED".equals(entry.phase())) continue;
                    // 결과가 없는 실행도 실제 중단을 먼저 기록해 나중에 오는 중단 요청을 확인할 수 있다.
                    workerApiClient.stopped(entry);
                    resultJournal.confirmedStop(entry);
                }
            } catch (IOException failure) {
                safeToClaim = false;
                logger.log(Level.WARNING, "보관 실행 복구에 실패했습니다. 파일을 보존하고 새 claim을 보류합니다. Attempt=" + entry.task().attemptId(), failure);
            }
        }
        return safeToClaim;
    }

    boolean underPressure() throws IOException {
        boolean pressure = resultJournal.retainedBytes() >= submissionConfiguration.retentionPressureBytes();
        if (pressure) logger.warning("결과 보관 압력 기준에 도달했습니다. 파일을 삭제하지 않고 신규 claim을 중단합니다.");
        return pressure;
    }

    /** PID 재사용을 시작 시각으로 구분하며 식별 불가능한 실행의 종료를 추정하지 않는다. */
    private void ensureStopped(ResultJournal.Entry entry) throws IOException, InterruptedException {
        if ("PREPARING".equals(entry.phase()) || "STOPPED".equals(entry.phase()) || "STOP_CONFIRMED".equals(entry.phase())) return;
        if (entry.processId() == null || entry.processStartedAt() == null) {
            throw new IOException("이전 Blender 프로세스 식별 정보가 없어 실제 종료를 확인할 수 없습니다.");
        }
        ProcessHandle process = ProcessHandle.of(entry.processId()).orElse(null);
        if (process == null || !process.isAlive()) return;
        if (!process.info().startInstant().orElseThrow(() -> new IOException("이전 프로세스의 시작 시각을 확인할 수 없습니다."))
                .equals(entry.processStartedAt())) return;
        var handles = new ArrayList<>(process.descendants().toList());
        handles.add(process);
        handles.forEach(ProcessHandle::destroyForcibly);
        for (ProcessHandle handle : handles) {
            try { handle.onExit().get(10, TimeUnit.SECONDS); }
            catch (TimeoutException | ExecutionException failure) {
                throw new IOException("이전 Blender 프로세스의 종료를 확인하지 못했습니다.", failure);
            }
        }
    }
}
