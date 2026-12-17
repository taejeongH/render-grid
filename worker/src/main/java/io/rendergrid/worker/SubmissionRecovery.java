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
        this(new ResultJournal(workDirectory), workerApiClient, submissionConfiguration, sleeper);
    }

    SubmissionRecovery(ResultJournal resultJournal, WorkerApiClient workerApiClient,
                       SubmissionConfiguration submissionConfiguration, SubmissionRetry.Sleeper sleeper) {
        this.resultJournal = resultJournal;
        this.workerApiClient = workerApiClient;
        this.submissionConfiguration = submissionConfiguration;
        this.submissionRetry = new SubmissionRetry(submissionConfiguration.retryPolicy(), System::nanoTime,
                () -> ThreadLocalRandom.current().nextDouble(), sleeper);
    }

    ResultJournal journal() { return resultJournal; }
    /** 중단 확인 응답의 명시적 최종 처분으로 삭제된 Job에 대한 복구 기록이 남지 않게 한다. */
    void confirmCancellation(ResultJournal.Entry entry, String disposition) throws IOException {
        if (disposition == null || !List.of("CANCELLED", "ALREADY_COMPLETED").contains(disposition)) {
            throw new IOException("로컬 결과를 정리할 수 있는 확정 처분이 아닙니다.");
        }
        resultJournal.discard(entry);
    }
    boolean hasPendingResults() throws IOException {
        return resultJournal.entries().stream().anyMatch(entry -> "PENDING".equals(entry.phase()));
    }

    /** 정상 권한 거부 시 별도 후보 심사로 전환하며 모든 파일 삭제는 확정 응답 뒤에만 한다. */
    void submit(ResultJournal.Entry entry, BooleanSupplier cancelled) throws IOException, InterruptedException {
        if (!"PENDING".equals(entry.phase())) throw new IOException("실제 렌더 종료 뒤 게시한 결과만 제출할 수 있습니다.");
        resultJournal.verify(entry);
        Round round = new Round(cancelled);
        var multipartStore = new MultipartReceiptStore(resultJournal);
        var initial = round.readMultipart(entry, multipartStore);
        // 기존 NORMAL Complete 불명 기록만 라운드 시작 시 한 번 조회한다.
        if (initial != null && initial.purpose() == S3TransferReceipt.Purpose.NORMAL
                && initial.stage() == MultipartReceipt.Stage.COMPLETE_STARTED) {
            if (!initial.held()) MultipartSubmission.hold(entry, multipartStore, initial);
            var held = round.readMultipart(entry, multipartStore);
            var verified = round.request(() -> workerApiClient.multipartStatus(entry, held));
            multipartStore.recoverCompleted(entry, held, verified);
        }
        if (!submissionConfiguration.s3DirectTestEnabled() && new S3TransferReceiptStore(resultJournal).hasAny(entry))
            throw new IOException("S3 영수증이 있는 결과는 HTTP 경로로 자동 전환하지 않고 보존합니다.");
        try {
            submitWithAdoptionRetry(entry, round, () -> {
                var receipt = round.readMultipart(entry, multipartStore);
                if (round.newCandidateIntent != null && !round.newCandidateIntent.equals(receipt)) {
                    throw new IOException("검증한 후보의 채택 기록이 변경되어 원본을 보존합니다.");
                }
                if (receipt != null) {
                    if (receipt.held()) throw new IOException("보류된 Multipart 원본을 보존합니다.");
                    if (receipt.stage() == MultipartReceipt.Stage.PREPARED
                            || receipt.stage() == MultipartReceipt.Stage.COMPLETE_STARTED) {
                        MultipartSubmission.hold(entry, multipartStore, receipt);
                        throw new IOException("이전 Multipart 제어 응답이 불명확해 원본을 보존합니다.");
                    }
                    if (receipt.stage() != MultipartReceipt.Stage.AUTHORIZED
                            && receipt.stage() != MultipartReceipt.Stage.UPLOADING) {
                        finishMultipart(entry, receipt, round, false);
                        return;
                    }
                }
                round.request(() -> { workerApiClient.stopped(entry); return null; });
                String decision = round.request(() -> workerApiClient.candidate(entry, "check"));
                if ("NORMAL".equals(decision)) {
                    try {
                        if(submissionConfiguration.s3DirectTestEnabled()) decision=submitS3(entry,S3TransferReceipt.Purpose.NORMAL,round);
                        else {
                            round.request(() -> { workerApiClient.uploadOutput(entry.task().attemptId(), entry.workerId(), resultJournal.output(entry)); return null; });
                            round.request(() -> { workerApiClient.complete(entry.task().attemptId(), entry.workerId(), entry.fileFormat()); return null; });
                            decision = "ACCEPTED";
                        }
                    } catch (WorkerApiException failure) {
                        if (failure.statusCode() != 409 || round.multipartPurpose != null) throw failure;
                        decision = round.request(() -> workerApiClient.candidate(entry, "check"));
                        if ("NORMAL".equals(decision)) throw failure;
                    }
                }
                if ("UPLOAD".equals(decision)) {
                    try {
                        if(submissionConfiguration.s3DirectTestEnabled()) decision=submitS3(entry,S3TransferReceipt.Purpose.CANDIDATE,round);
                        else {
                            round.request(() -> { workerApiClient.uploadCandidate(entry, resultJournal.output(entry)); return null; });
                            decision = round.request(() -> workerApiClient.candidate(entry, "adopt"));
                        }
                    } catch (WorkerApiException failure) {
                        if (failure.statusCode() != 409 || round.multipartPurpose != null) throw failure;
                        decision = round.request(() -> workerApiClient.candidate(entry, "check"));
                        if ("UPLOAD".equals(decision) || "NORMAL".equals(decision)) throw failure;
                    }
                }
                if (!List.of("ACCEPTED", "CANCELLED", "ROUND_CHANGED", "ALREADY_COMPLETED").contains(decision)) {
                    throw new IOException("결과 후보 처리가 확정되지 않았습니다.");
                }
            });
        } catch (WorkerApiException failure) {
            if (isRemovedTarget(failure)) throw holdRemovedTarget(entry, failure);
            throw failure;
        }
        var completed = round.readMultipart(entry, multipartStore);
        if (completed != null && (completed.held() || completed.stage() != MultipartReceipt.Stage.FINAL_ACKNOWLEDGED)) {
            throw new IOException("Multipart 최종 응답이 저장되지 않아 원본을 보존합니다.");
        }
        resultJournal.discard(entry);
    }

    /** 이번 제출에서 검증한 후보만 예산 소진 뒤 채택 전용 라운드를 한 번 더 허용한다. */
    private void submitWithAdoptionRetry(ResultJournal.Entry entry, Round round, SubmissionRetry.Operation operation)
            throws IOException, InterruptedException {
        try {
            submissionRetry.run(operation, round.cancelled);
        } catch (IOException exhausted) {
            if (round.newCandidateIntent == null || !(exhausted instanceof SubmissionRetry.LimitExceededException
                    || exhausted instanceof WorkerTransportException
                    || exhausted instanceof WorkerApiException api && api.isRetryable())) throw exhausted;

            var adoption = new Round(round.cancelled);
            var store = new MultipartReceiptStore(resultJournal);
            try {
                submissionRetry.run(() -> {
                    var saved = adoption.readMultipart(entry, store);
                    if (!round.newCandidateIntent.equals(saved)) {
                        throw new IOException("검증한 후보의 채택 기록이 변경되어 원본을 보존합니다.");
                    }
                    finishMultipart(entry, saved, adoption, false);
                }, round.cancelled);
            } catch (IOException | InterruptedException failure) {
                failure.addSuppressed(exhausted);
                throw failure;
            }
        }
    }

    /** 각 응답의 정확한 version을 저장한 뒤 다음 단계로 진행하고 불명확한 PUT은 반복하지 않는다. */
    private String submitS3(ResultJournal.Entry entry,S3TransferReceipt.Purpose purpose,Round round) throws IOException,InterruptedException {
        var multipart=submissionConfiguration.multipartConfiguration();
        boolean existingPut=new S3TransferReceiptStore(resultJournal).hasAny(entry);
        if(round.multipartPurpose != null || new MultipartReceiptStore(resultJournal).hasAny(entry)||(multipart.enabled()&&entry.fileSize()>=multipart.thresholdBytes()&&!existingPut)){
            if(new S3TransferReceiptStore(resultJournal).hasAny(entry))throw new IOException("단일 PUT 기록을 Multipart로 자동 전환하지 않습니다.");
            if (round.multipartPurpose != null && round.multipartPurpose != purpose) {
                throw new IOException("기존 Multipart 목적을 변경할 수 없습니다.");
            }
            round.multipartPurpose = purpose;
            var verified=new MultipartSubmission(resultJournal,workerApiClient,multipart).transfer(entry,purpose,round::beforeRequest);
            finishMultipart(entry, verified, round, true);
            return "ACCEPTED";
        }
        new LocalResultValidator().validate(resultJournal.output(entry),entry.fileFormat());
        S3TransferReceiptStore store=new S3TransferReceiptStore(resultJournal);
        var inspection=store.inspect(entry,purpose);
        if(inspection.held() && !"MISSING".equals(inspection.reason()))throw new IOException("S3 전송 기록을 확정할 수 없어 원본을 보존합니다.",inspection.cause());
        S3TransferReceipt receipt=inspection.receipt();
        if(receipt!=null && receipt.stage()==S3TransferReceipt.Stage.PUT_STARTED){
            store.save(entry,copyReceipt(receipt,receipt.stage(),null,true));
            throw new IOException("이전 PUT의 정확한 version이 없어 원본을 보존합니다.");
        }
        if(receipt==null || receipt.stage()==S3TransferReceipt.Stage.AUTHORIZED){
            var prior=receipt;
            var authorization=round.request(()->workerApiClient.authorizeS3(entry,purpose,prior==null?null:prior.transferId()));
            if(receipt==null){
                receipt=new S3TransferReceipt(authorization.transferId(),purpose,S3TransferReceipt.UploadMode.PUT,entry.task().taskId(),entry.task().attemptId(),entry.workerId(),entry.task().executionRound(),entry.task().inputFingerprint(),entry.fileFormat(),entry.fileSize(),entry.sha256(),S3TransferReceipt.Stage.AUTHORIZED,null,false);
                store.save(entry,receipt);
            }
            receipt=copyReceipt(receipt,S3TransferReceipt.Stage.PUT_STARTED,null,false);store.save(entry,receipt);
            String version;
            try{version=round.request(()->workerApiClient.putS3(authorization,resultJournal.output(entry)));}
            catch(IOException | InterruptedException failure){
                try{store.save(entry,copyReceipt(receipt,receipt.stage(),null,true));}catch(IOException | RuntimeException cleanup){failure.addSuppressed(cleanup);}throw failure;
            }
            receipt=copyReceipt(receipt,S3TransferReceipt.Stage.UPLOADED,version,false);store.save(entry,receipt);
        }
        if(receipt.stage()==S3TransferReceipt.Stage.UPLOADED){
            var uploaded=receipt;
            if(!round.request(()->workerApiClient.verifyS3(entry,uploaded))){
                store.save(entry,copyReceipt(receipt,receipt.stage(),receipt.exactVersionId(),true));
                throw new IOException("서버가 S3 전송을 보류해 로컬 결과를 보존합니다.");
            }
            receipt=copyReceipt(receipt,S3TransferReceipt.Stage.SERVER_VERIFIED,receipt.exactVersionId(),false);store.save(entry,receipt);
        }
        var verified=receipt;
        String decision=round.request(()->workerApiClient.finishS3(entry,verified));
        if("ACCEPTED".equals(decision) && receipt.stage()!=S3TransferReceipt.Stage.FINAL_ACKNOWLEDGED)
            store.save(entry,copyReceipt(receipt,S3TransferReceipt.Stage.FINAL_ACKNOWLEDGED,receipt.exactVersionId(),false));
        return decision;
    }
    private S3TransferReceipt copyReceipt(S3TransferReceipt receipt,S3TransferReceipt.Stage stage,String version,boolean held){
        return new S3TransferReceipt(receipt.transferId(),receipt.purpose(),receipt.uploadMode(),receipt.taskId(),receipt.attemptId(),receipt.workerId(),receipt.executionRound(),receipt.inputFingerprint(),receipt.fileFormat(),receipt.fileSize(),receipt.wholeSha256(),stage,version,held);
    }
    /** FINISH_STARTED 재개도 서버의 인증된 동일 Output lookup을 먼저 거친다. 일반 candidate 판정만으로 정리하지 않는다. */
    private void finishMultipart(ResultJournal.Entry entry, MultipartReceipt receipt, Round round, boolean justVerified)
            throws IOException, InterruptedException {
        if (receipt.held()) throw new IOException("보류된 Multipart 기록은 확정할 수 없습니다.");
        var store=new MultipartReceiptStore(resultJournal);
        if(receipt.stage()==MultipartReceipt.Stage.FINAL_ACKNOWLEDGED)return;
        if(receipt.stage()==MultipartReceipt.Stage.SERVER_VERIFIED){
            receipt=receipt.copy(receipt.purpose(),MultipartReceipt.Stage.FINISH_STARTED,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),receipt.exactVersionId(),receipt.composite(),false);store.save(entry,receipt);
        }
        if(receipt.stage()!=MultipartReceipt.Stage.FINISH_STARTED)throw new IOException("Multipart 최종 확정 진행 기록이 다릅니다.");
        var intent=receipt;
        if (intent.purpose() == S3TransferReceipt.Purpose.CANDIDATE && justVerified) {
            round.newCandidateIntent = intent;
        }
        try{round.request(()->{workerApiClient.finishMultipart(entry,intent);return null;});}
        catch(WorkerApiException failure){
            if(!failure.isRetryable())try{MultipartSubmission.hold(entry,store,receipt);}catch(IOException|RuntimeException preservation){failure.addSuppressed(preservation);}
            throw failure;
        }
        catch(IOException failure){
            if(!(failure instanceof WorkerTransportException)&&!(failure instanceof SubmissionRetry.LimitExceededException))
                try{MultipartSubmission.hold(entry,store,receipt);}catch(IOException|RuntimeException preservation){failure.addSuppressed(preservation);}
            throw failure;
        }
        receipt=receipt.copy(receipt.purpose(),MultipartReceipt.Stage.FINAL_ACKNOWLEDGED,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),receipt.exactVersionId(),receipt.composite(),false);store.save(entry,receipt);
    }

    private boolean isRemovedTarget(WorkerApiException failure) {
        return failure.statusCode() == 404 && "RESULT_RECOVERY_TARGET_REMOVED".equals(failure.errorCode());
    }

    private SubmissionHeldException holdRemovedTarget(ResultJournal.Entry entry, WorkerApiException failure) throws IOException {
        resultJournal.holdRemovedTarget(entry);
        return new SubmissionHeldException(failure);
    }

    @FunctionalInterface private interface Request<T> { T send() throws IOException, InterruptedException; }

    /** 심사와 업로드 및 완료를 합해 한 라운드에서 보내는 전체 HTTP 요청 수를 제한한다. */
    private final class Round {
        private final long started = System.nanoTime();
        private final BooleanSupplier cancelled;
        private int requests;
        private S3TransferReceipt.Purpose multipartPurpose;
        private MultipartReceipt newCandidateIntent;

        MultipartReceipt readMultipart(ResultJournal.Entry entry, MultipartReceiptStore store) throws IOException {
            if (!store.hasAny(entry)) {
                if (multipartPurpose != null) throw new IOException("Multipart 기록이 사라졌습니다.");
                return null;
            }
            if (!submissionConfiguration.s3DirectTestEnabled() || !submissionConfiguration.multipartConfiguration().enabled()
                    || new S3TransferReceiptStore(resultJournal).hasAny(entry)) {
                throw new IOException("기존 Multipart 전송 방식을 확정할 수 없습니다.");
            }
            var normal = store.load(entry, S3TransferReceipt.Purpose.NORMAL);
            var candidate = store.load(entry, S3TransferReceipt.Purpose.CANDIDATE);
            if ((normal == null) == (candidate == null)) {
                throw new IOException("Multipart 기록이 사라졌거나 두 목적의 기록이 함께 있습니다.");
            }
            var current = normal != null ? normal : candidate;
            if (multipartPurpose != null && multipartPurpose != current.purpose()) {
                throw new IOException("Multipart 기록의 목적이 변경되었습니다.");
            }
            multipartPurpose = current.purpose();
            return current;
        }

        Round(BooleanSupplier cancelled) { this.cancelled = cancelled; }
        <T> T request(Request<T> request) throws IOException, InterruptedException {
            beforeRequest();return request.send();
        }
        void beforeRequest()throws IOException,InterruptedException{
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedException("결과 제출이 중단되었습니다.");
            if (requests >= submissionConfiguration.retryPolicy().maxAttempts()
                    || System.nanoTime() - started >= submissionConfiguration.retryPolicy().maxElapsed().toNanos()) {
                throw new SubmissionRetry.LimitExceededException();
            }
            requests++;
        }
    }

    /** 기동 또는 실패 후 처음 성공한 재연결에서만 호출하며 주기마다 새 제출 라운드를 만들지 않는다. */
    boolean recover() throws IOException, InterruptedException {
        boolean safeToClaim = true;
        for (ResultJournal.Entry entry : resultJournal.entries()) {
            // 미기동 수신은 결과 복구/실제 종료 보고 대상이 아니다. 새 Worker ID로 과거 실행을 재개하지 않는다.
            if (List.of("RECEIVED_LOCAL", "ACK_CONFIRMED").contains(entry.phase())) {
                resultJournal.abandonReceipt(entry);
                continue;
            }
            if ("ABANDONED_BEFORE_LAUNCH".equals(entry.phase())) continue;
            if ("HELD_TARGET_REMOVED".equals(entry.phase())) continue;
            boolean physicallyStopped = "PENDING".equals(entry.phase());
            try {
                if ("PENDING".equals(entry.phase())) submit(entry, () -> false);
                else {
                    ensureStopped(entry);
                    physicallyStopped = true;
                    var recovered = resultJournal.recoverReady(entry);
                    if (recovered.isPresent()) {
                        submit(recovered.get(), () -> false);
                        continue;
                    }
                    if ("STOP_CONFIRMED".equals(entry.phase())) continue;
                    // 결과가 없는 실행도 실제 중단을 먼저 기록해 나중에 오는 중단 요청을 확인할 수 있다.
                    submissionRetry.run(() -> workerApiClient.stopped(entry), () -> false);
                    resultJournal.confirmedStop(entry);
                }
            } catch (SubmissionHeldException held) {
                logger.log(Level.WARNING, "과거 결과를 별도 보류했습니다. Attempt=" + entry.task().attemptId(), held);
            } catch (WorkerApiException failure) {
                if (physicallyStopped && isRemovedTarget(failure)) {
                    SubmissionHeldException held = holdRemovedTarget(entry, failure);
                    logger.log(Level.WARNING, "종료된 과거 기록을 별도 보류했습니다. Attempt=" + entry.task().attemptId(), held);
                } else {
                    safeToClaim = false;
                    logger.log(Level.WARNING, "과거 실행 종료 보고를 확인하지 못해 claim을 보류합니다. Attempt=" + entry.task().attemptId(), failure);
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
