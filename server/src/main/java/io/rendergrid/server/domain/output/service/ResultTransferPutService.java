package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutResponse;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ResultTransferPutService {
    private final ProjectRepository projectRepository;
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final ResultTransferRepository resultTransferRepository;
    private final OutputService outputService;
    private final ResultCandidateService resultCandidateService;
    private final S3PutProperties s3PutProperties;
    private final ObjectProvider<S3PutGateway> s3PutGatewayProvider;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ResultTransferPutService(ProjectRepository projectRepository, JobRepository jobRepository,
            TaskRepository taskRepository, TaskAttemptRepository taskAttemptRepository,
            ResultTransferRepository resultTransferRepository, OutputService outputService,
            ResultCandidateService resultCandidateService, S3PutProperties s3PutProperties,
            ObjectProvider<S3PutGateway> s3PutGatewayProvider, Clock clock, PlatformTransactionManager transactionManager) {
        this.projectRepository = projectRepository; this.jobRepository = jobRepository; this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository; this.resultTransferRepository = resultTransferRepository;
        this.outputService = outputService; this.resultCandidateService = resultCandidateService;
        this.s3PutProperties = s3PutProperties; this.s3PutGatewayProvider = s3PutGatewayProvider;
        this.clock = clock; this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** 외부 I/O 앞뒤로 자격을 검사하며, 최종 TX 커밋 성공 후에만 서명 응답을 반환한다. */
    @Transactional(propagation = Propagation.NEVER)
    public ResultTransferPutResponse issue(long attemptId, Long workerId, String secret,
                                           ResultTransferPutRequest request, UUID transferId) {
        S3PutGateway gateway = s3PutGatewayProvider.getIfAvailable();
        if (!s3PutProperties.testEnabled() || gateway == null)
            throw new BusinessException(OutputErrorCode.RESULT_TRANSFER_DISABLED);
        if (request.fileSize() > s3PutProperties.maxFileSize()) throw new BusinessException(CommonErrorCode.UPLOAD_LIMIT_EXCEEDED);
        transactionTemplate.executeWithoutResult(status -> requireTransferSource(attemptId, workerId, secret, request));
        try { gateway.requireVersioning(); }
        catch (BusinessException failure) { throw failure; }
        catch (RuntimeException failure) { throw new BusinessException(OutputErrorCode.RESULT_TRANSFER_UNAVAILABLE, failure); }
        return transactionTemplate.execute(status -> {
            TaskAttempt source = requireTransferSource(attemptId, workerId, secret, request);
            String target = gateway.targetFingerprint();
            ResultTransfer transfer = findOrCreate(source, request, transferId, target);
            ResultTransferPutResponse response = gateway.presign(transfer);
            transfer.recordPutAuthorization(target, response.expiresAt(), clock.instant());
            resultTransferRepository.saveAndFlush(transfer);
            // 로컬 서명/저장 도중 권한 만료도 최종 커밋 전에 검사한다. 저장소 요청은 여기 없다.
            requireTransferSource(attemptId, workerId, secret, request);
            return response;
        });
    }

    /** 기존 전송 기능이 같은 Project→Job 순서와 normal/candidate 자격을 재사용한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public TaskAttempt requireTransferSource(long attemptId, Long workerId, String secret, ResultTransferPutRequest request) {
        List<Long> jobs = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobs.isEmpty()) throw invalidOwnership();
        long jobId = jobs.getFirst();
        long projectId = jobRepository.findProjectId(jobId).orElseThrow(this::invalidOwnership);
        var project = projectRepository.findByIdForUpdate(projectId).orElseThrow(this::invalidOwnership);
        if (project.isDeleting()) throw new BusinessException(ProjectErrorCode.PROJECT_DELETING);
        var job = jobRepository.findByIdForUpdate(jobId).orElseThrow(this::invalidOwnership);
        TaskAttempt source;
        if (request.purpose() == ResultTransfer.Purpose.NORMAL) {
            if (workerId == null || workerId < 1) throw invalidOwnership();
            source = outputService.requireActiveTransferSource(attemptId, workerId);
        } else {
            if (secret == null || secret.isBlank()) throw invalidOwnership();
            source = resultCandidateService.requireTransferSource(attemptId, secret, request.metadata());
        }
        var task = taskRepository.findById(source.getTaskId()).orElseThrow(this::invalidOwnership);
        if (request.executionRound() != task.getExecutionRound() || source.getExecutionRound() != task.getExecutionRound()
                || !request.inputFingerprint().equals(source.getInputFingerprint())
                || !request.inputFingerprint().equals(RecoveryCredential.fingerprint(job, task)))
            throw new BusinessException(OutputErrorCode.RESULT_INPUT_MISMATCH);
        return source;
    }

    private ResultTransfer findOrCreate(TaskAttempt source, ResultTransferPutRequest request, UUID transferId, String target) {
        var matches = resultTransferRepository.findByAttemptIdAndPurposeAndUploadMode(source.getId(), request.purpose(), ResultTransfer.UploadMode.PUT);
        if (matches.size() > 1) throw conflict();
        if (matches.isEmpty()) {
            if (transferId != null) throw conflict();
            UUID id = UUID.randomUUID();
            return new ResultTransfer(id, source.getTaskId(), source.getId(), request.executionRound(), request.inputFingerprint(),
                    request.purpose(), s3PutProperties.bucket(), "attempt-results/" + source.getId() + "/transfers/" + id,
                    request.fileSize(), request.fileFormat(), request.sha256(), clock.instant());
        }
        ResultTransfer existing = matches.getFirst();
        if ((transferId != null && !transferId.equals(existing.getId())) || existing.getState() != ResultTransfer.State.ISSUED
                || !target.equals(existing.getStorageTargetFingerprint()) || !s3PutProperties.bucket().equals(existing.getBucket())
                || existing.getExecutionRound() != request.executionRound() || !existing.getInputFingerprint().equals(request.inputFingerprint())
                || existing.getExpectedSize() != request.fileSize() || !existing.getFileFormat().equals(request.fileFormat())
                || !existing.getWorkerWholeSha256().equals(request.sha256())) throw conflict();
        return existing;
    }
    private BusinessException invalidOwnership() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
    private BusinessException conflict() { return new BusinessException(OutputErrorCode.OUTPUT_CONFLICT); }
}
