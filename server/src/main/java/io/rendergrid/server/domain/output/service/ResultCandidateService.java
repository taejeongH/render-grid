package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ResultCandidateService {
    public record Decision(String status) {}
    private record Context(Job job, Task task, TaskAttempt source) {}
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final RenderOutputRepository renderOutputRepository;
    private final OutputStorage outputStorage;
    private final JobService jobService;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ResultCandidateService(JobRepository jobRepository, TaskRepository taskRepository,
            TaskAttemptRepository taskAttemptRepository, RenderOutputRepository renderOutputRepository,
            OutputStorage outputStorage, JobService jobService, Clock clock, PlatformTransactionManager transactionManager) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.renderOutputRepository = renderOutputRepository;
        this.outputStorage = outputStorage;
        this.jobService = jobService;
        this.clock = clock;
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** 작은 식별 정보로 필요성을 먼저 확인하며 이 판정은 채택 예약이 아니다. */
    @Transactional
    public Decision check(long attemptId, String secret, ResultCandidateRequest request) {
        Context context = lock(attemptId, secret);
        String decision = decision(context, request);
        if (decision == null && context.source().isActive()
                && Long.valueOf(attemptId).equals(context.task().getCurrentAttemptId())
                && context.source().getLeaseExpiresAt().isAfter(clock.instant())) decision = "NORMAL";
        return new Decision(decision == null ? "UPLOAD" : decision);
    }

    /** 수신·검증은 잠금 밖에서 하고 보관 직전에 상태를 재검사한다. */
    public void upload(long attemptId, String secret, ResultCandidateRequest request, InputStream input) throws IOException {
        transactionTemplate.executeWithoutResult(status -> requireUseful(lock(attemptId, secret), request));
        Path staged = outputStorage.stage(input);
        Throwable failure = null;
        try {
            verify(staged, request);
            transactionTemplate.executeWithoutResult(status -> {
                requireUseful(lock(attemptId, secret), request);
                try { outputStorage.install(attemptId, staged); }
                catch (IOException storageFailure) { throw new UncheckedIOException(storageFailure); }
            });
        } catch (UncheckedIOException storageFailure) {
            failure = storageFailure.getCause();
            throw storageFailure.getCause();
        } catch (IOException | RuntimeException | Error uploadFailure) {
            failure = uploadFailure;
            throw uploadFailure;
        } finally { outputStorage.discard(staged, failure); }
    }

    /** 파일 검증 뒤 같은 Job 잠금에서 단일 결과를 확정하고 대체 실행의 중단 요청을 남긴다. */
    @Transactional(rollbackFor = IOException.class)
    public Decision adopt(long attemptId, String secret, ResultCandidateRequest request) throws IOException {
        Context context = lock(attemptId, secret);
        String decision = decision(context, request);
        if (decision != null) return new Decision(decision);
        verify(outputStorage.file(attemptId), request);
        var stored = outputStorage.inspect(attemptId).orElseThrow(() -> new BusinessException(OutputErrorCode.OUTPUT_NOT_UPLOADED));
        var now = clock.instant();
        RenderOutput output = new RenderOutput(context.task().getId(), attemptId, stored.storagePath(),
                stored.fileFormat(), stored.fileSize(), now);
        output.recordAdoption(request.sha256(), now);
        return adoptOutput(context, output, now);
    }

    /** 상위 서비스의 Project→Job TX에서 검증된 S3 위치만 기존 후보 판단과 원자적 채택에 연결한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Decision adoptVerifiedS3(long attemptId, String secret, ResultCandidateRequest request, RenderOutput expected) {
        Context context = lock(attemptId, secret);
        String decision = decision(context, request);
        if (decision != null) {
            if ("ACCEPTED".equals(decision) && !renderOutputRepository.findByTaskId(context.task().getId()).orElseThrow().sameS3Identity(expected))
                throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
            return new Decision(decision);
        }
        if (expected.getStorageBackend() != ResultStorageBackend.S3
                || !expected.getTaskId().equals(context.task().getId()) || !expected.getAttemptId().equals(attemptId)
                || expected.getFileSize() != request.fileSize() || !expected.getFileFormat().equals(request.fileFormat())
                || !expected.getSha256().equals(request.sha256()))
            throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
        var now = clock.instant();
        expected.recordAdoption(request.sha256(), now);
        return adoptOutput(context, expected, now);
    }

    private Decision adoptOutput(Context context, RenderOutput output, Instant now) {
        renderOutputRepository.save(output);
        // 검증 전에 새 실행을 중단하지 않는다. 결과 확정과 중단 요청은 함께 커밋한다.
        for (TaskAttempt other : taskAttemptRepository.findByTaskIdAndExecutionRound(context.task().getId(), context.task().getExecutionRound())) {
            if (!other.getId().equals(context.source().getId())) other.requestSupersededStop(now);
        }
        if (context.source().isActive()) context.source().expire(now);
        context.task().adoptResult(now);
        context.job().prepareResultAdoption(now);
        jobService.aggregateJobStatus(context.task().getJobId());
        return new Decision("ACCEPTED");
    }

    /** 재시작 Worker의 복구 자격으로 이전 실행의 실제 중단만 확인하며 권한은 복원하지 않는다. */
    @Transactional
    public void confirmStopped(long attemptId, String secret) {
        confirmStopped(attemptId, secret, null);
    }

    @Transactional
    public void confirmStopped(long attemptId, String secret, Long sourceTaskId) {
        Context context = lock(attemptId, secret, sourceTaskId);
        if (sourceTaskId != null && !sourceTaskId.equals(context.task().getId())) throw invalidCredential();
        context.source().recordPhysicalStop(clock.instant());
    }

    private Context lock(long attemptId, String secret) {
        return lock(attemptId, secret, null);
    }

    private Context lock(long attemptId, String secret, Long sourceTaskId) {
        List<Long> jobIds = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobIds.isEmpty()) throw missingTarget(attemptId, sourceTaskId);
        Job job = jobRepository.findByIdForUpdate(jobIds.getFirst()).orElseThrow(() -> missingTarget(attemptId, sourceTaskId));
        TaskAttempt source = taskAttemptRepository.findById(attemptId).orElseThrow(() -> missingTarget(attemptId, sourceTaskId));
        if (!RecoveryCredential.matches(secret, source.getRecoverySecretHash())) throw invalidCredential();
        Task task = taskRepository.findById(source.getTaskId()).orElseThrow(this::invalidCredential);
        return new Context(job, task, source);
    }

    /** 내부 인증 후 지정한 과거 Attempt와 Task가 모두 사라진 경우만 구분한다. 파일 삭제 허가는 아니다. */
    private BusinessException missingTarget(long attemptId, Long sourceTaskId) {
        if (sourceTaskId != null && !taskAttemptRepository.existsById(attemptId) && !taskRepository.existsById(sourceTaskId)) {
            return new BusinessException(OutputErrorCode.RESULT_RECOVERY_TARGET_REMOVED);
        }
        return invalidCredential();
    }

    private String decision(Context context, ResultCandidateRequest request) {
        if (context.job().getStatus() == JobStatus.CANCELLING || context.job().getStatus() == JobStatus.CANCELLED
                || context.task().getStatus() == TaskStatus.CANCELLED) return "CANCELLED";
        if (request.executionRound() != context.task().getExecutionRound()
                || context.source().getExecutionRound() != context.task().getExecutionRound()) return "ROUND_CHANGED";
        if (!request.inputFingerprint().equals(context.source().getInputFingerprint())
                || !request.inputFingerprint().equals(RecoveryCredential.fingerprint(context.job(), context.task()))) {
            throw new BusinessException(OutputErrorCode.RESULT_INPUT_MISMATCH);
        }
        if (context.source().getStartedAt() == null || context.source().getExecutionStoppedAt() == null) {
            throw new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID);
        }
        RenderOutput existing = renderOutputRepository.findByTaskId(context.task().getId()).orElse(null);
        if (existing != null) {
            if (!existing.getAttemptId().equals(context.source().getId())) return "ALREADY_COMPLETED";
            String storedHash = existing.getSha256();
            if (storedHash == null) {
                try { storedHash = hash(outputStorage.file(existing.getAttemptId())); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            }
            if (existing.getFileSize() != request.fileSize() || !existing.getFileFormat().equals(request.fileFormat())
                    || !storedHash.equals(request.sha256())) throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
            return "ACCEPTED";
        }
        return null;
    }

    private void requireUseful(Context context, ResultCandidateRequest request) {
        if (decision(context, request) != null) throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
    }

    private void verify(Path file, ResultCandidateRequest request) throws IOException {
        if (Files.size(file) != request.fileSize() || !outputStorage.validate(file).equals(request.fileFormat())
                || !hash(file).equals(request.sha256())) throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
    }

    private String hash(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65536];
                for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", failure); }
    }

    /** 기존 check의 UPLOAD 판정만 신규 전송에 허용하며 NORMAL/확정/취소는 확대 해석하지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public TaskAttempt requireTransferSource(long attemptId, String secret, ResultCandidateRequest request) {
        if (!"UPLOAD".equals(check(attemptId, secret, request).status()))
            throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
        return taskAttemptRepository.findById(attemptId).orElseThrow(this::invalidCredential);
    }

    private BusinessException invalidCredential() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
}
