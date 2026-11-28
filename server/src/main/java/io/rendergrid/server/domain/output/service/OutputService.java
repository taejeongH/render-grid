package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.output.dto.CompleteOutputRequest;
import io.rendergrid.server.domain.output.dto.CompleteOutputResponse;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.service.OutputStorage.StoredOutput;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OutputService {
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final RenderOutputRepository renderOutputRepository;
    private final JobService jobService;
    private final OutputStorage outputStorage;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public OutputService(JobRepository jobRepository, TaskRepository taskRepository,
                         TaskAttemptRepository taskAttemptRepository, RenderOutputRepository renderOutputRepository,
                         JobService jobService, OutputStorage outputStorage,
                         Clock clock, PlatformTransactionManager transactionManager) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.renderOutputRepository = renderOutputRepository;
        this.jobService = jobService;
        this.outputStorage = outputStorage;
        this.clock = clock;
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 전송 전후의 짧은 트랜잭션에서 현재 소유권을 확인하고 검증한 파일을 Attempt별로 보관한다.
     * 전송 중에는 Job 잠금을 풀어 Heartbeat를 허용하며 업로드 성공만으로 결과를 공개하지 않는다.
     * 요청 임시 파일은 정리하되 원인 예외에 정리 실패를 함께 보존한다.
     */
    public void upload(long attemptId, long workerId, InputStream input) throws IOException {
        transactionTemplate.executeWithoutResult(status -> lockOwned(attemptId, workerId));
        // 전송 중에는 Job 잠금을 해제해 Heartbeat의 Lease 갱신을 허용한다.
        Path staged = outputStorage.stage(input);
        Throwable failure = null;
        try {
            outputStorage.validate(staged);
            transactionTemplate.executeWithoutResult(status -> {
                Owned owned = lockOwned(attemptId, workerId);
                try {
                    if (owned.output() != null && !outputStorage.hasOriginal(attemptId)) {
                        throw new IOException("등록된 결과 파일이 없습니다.");
                    }
                    outputStorage.install(attemptId, staged);
                }
                catch (IOException storageFailure) { throw new UncheckedIOException(storageFailure); }
            });
        } catch (UncheckedIOException storageFailure) {
            failure = storageFailure.getCause();
            throw storageFailure.getCause();
        } catch (IOException | RuntimeException | Error uploadFailure) {
            failure = uploadFailure;
            throw uploadFailure;
        } finally {
            outputStorage.discard(staged, failure);
        }
    }

    /**
     * Job 잠금 아래 결과 파일을 검증하고 RenderOutput 등록·Task와 Attempt 완료·Job 집계를 함께 확정한다.
     * 동일한 완료 재요청은 기존 결과를 반환하며 새 완료는 파일 검사와 집계 후에도 Lease가 유효해야 한다.
     * DB 롤백 시 이미 보관한 파일은 재요청에 쓸 수 있도록 남긴다.
     */
    @Transactional(rollbackFor = IOException.class)
    public CompleteOutputResponse complete(long attemptId, long workerId, CompleteOutputRequest request) throws IOException {
        Owned owned = lockOwned(attemptId, workerId);
        StoredOutput storedOutput = outputStorage.inspect(attemptId).orElse(null);
        if (storedOutput == null) {
            if (owned.output() != null) throw new IOException("등록된 결과 파일이 없습니다.");
            throw new BusinessException(OutputErrorCode.OUTPUT_NOT_UPLOADED);
        }
        String format = storedOutput.fileFormat();
        if (!format.equals(request.fileFormat())) throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
        if (owned.output() != null) {
            if (!format.equals(owned.output().getFileFormat()) || storedOutput.fileSize() != owned.output().getFileSize()) {
                throw new IOException("등록된 결과 파일의 정보가 일치하지 않습니다.");
            }
            return new CompleteOutputResponse(owned.task().getId(), TaskStatus.COMPLETED);
        }
        // 파일은 업로드 단계에서 변경 불가능하게 보관한다. DB 실패 시에도 재요청에 사용한다.
        return finishOwned(owned, new RenderOutput(owned.task().getId(), attemptId,
                storedOutput.storagePath(), format, storedOutput.fileSize(), clock.instant()));
    }

    /** 상위 서비스가 Project→Job 잠금과 전송 검증을 마친 S3 NORMAL 결과만 기존 완료 전이에 연결한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public CompleteOutputResponse completeVerifiedS3(long attemptId, long workerId, RenderOutput expected) {
        Owned owned = lockOwned(attemptId, workerId);
        if (expected.getStorageBackend() != ResultStorageBackend.S3 || !expected.getTaskId().equals(owned.task().getId())
                || !expected.getAttemptId().equals(attemptId)) throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
        if (owned.attempt().getStopRequestedAt() != null) throw invalidOwnership();
        if (owned.output() != null) {
            RenderOutput existing = owned.output();
            if (existing.getStorageBackend() != ResultStorageBackend.S3 || !existing.locator().equals(expected.locator())
                    || !Objects.equals(existing.getResultTransferId(), expected.getResultTransferId())
                    || !Objects.equals(existing.getSha256(), expected.getSha256())
                    || !existing.getFileFormat().equals(expected.getFileFormat()) || existing.getFileSize() != expected.getFileSize()
                    || existing.getVerificationProof() != expected.getVerificationProof()
                    || !Objects.equals(existing.getStorageChecksumType(), expected.getStorageChecksumType())
                    || !Objects.equals(existing.getStorageChecksumValue(), expected.getStorageChecksumValue()))
                throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);
            return new CompleteOutputResponse(owned.task().getId(), TaskStatus.COMPLETED);
        }
        return finishOwned(owned, expected);
    }

    private CompleteOutputResponse finishOwned(Owned owned, RenderOutput output) {
        Instant now = output.getCreatedAt();
        renderOutputRepository.save(output);
        owned.task().complete(owned.attempt(), now);
        owned.attempt().complete(now);
        jobService.aggregateJobStatus(owned.task().getJobId());
        // 파일 검사와 집계 도중 Lease가 만료된 경우 DB 변경을 모두 취소한다.
        if (!owned.attempt().getLeaseExpiresAt().isAfter(clock.instant())) throw invalidOwnership();
        return new CompleteOutputResponse(owned.task().getId(), TaskStatus.COMPLETED);
    }

    /**
     * Job을 먼저 잠그고 Worker·현재 Attempt 참조를 확인해 결과 처리 권한을 판정한다.
     * 이미 완료한 동일 현재 Attempt는 종료·Lease 만료 후에도 중복 응답을 허용한다.
     * 새 결과 확정에는 실행 중 상태와 유효한 Lease를 모두 요구한다.
     */
    private Owned lockOwned(long attemptId, long workerId) {
        List<Long> jobIds = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobIds.isEmpty()) throw invalidOwnership();
        Job job = jobRepository.findByIdForUpdate(jobIds.getFirst()).orElseThrow(this::invalidOwnership);
        TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElseThrow(this::invalidOwnership);
        Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow(this::invalidOwnership);
        if (!attempt.getWorkerId().equals(workerId) || !Long.valueOf(attemptId).equals(task.getCurrentAttemptId())) throw invalidOwnership();
        RenderOutput output = renderOutputRepository.findByTaskId(task.getId()).orElse(null);
        if (output != null && output.getAttemptId().equals(attemptId) && task.getStatus() == TaskStatus.COMPLETED
                && attempt.getStatus() == AttemptStatus.COMPLETED) return new Owned(task, attempt, output);
        if (output != null || (job.getStatus() != JobStatus.PENDING && job.getStatus() != JobStatus.RUNNING)
                || task.getStatus() != TaskStatus.RUNNING || attempt.getStatus() != AttemptStatus.RUNNING
                || !attempt.getLeaseExpiresAt().isAfter(clock.instant())) throw invalidOwnership();
        return new Owned(task, attempt, null);
    }

    /** S3 허가는 새 활성 업로드에만 한정한다. 기존 HTTP의 완료 중복 허용은 바꾸지 않는다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public TaskAttempt requireActiveTransferSource(long attemptId, long workerId) {
        Owned owned = lockOwned(attemptId, workerId);
        if (owned.output() != null) throw invalidOwnership();
        return owned.attempt();
    }

    private BusinessException invalidOwnership() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
    private record Owned(Task task, TaskAttempt attempt, RenderOutput output) {}
}
