package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.CompleteOutputResponse;
import io.rendergrid.server.domain.output.dto.ResultCandidateRequest;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.time.Clock;
import java.util.UUID;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ResultTransferFinalizeService {
    private final ProjectRepository projectRepository;
    private final JobRepository jobRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final TaskRepository taskRepository;
    private final ResultTransferRepository resultTransferRepository;
    private final OutputService outputService;
    private final ResultCandidateService resultCandidateService;
    private final S3PutProperties s3PutProperties;
    private final ObjectProvider<S3PutGateway> s3PutGatewayProvider;
    private final Clock clock;

    public ResultTransferFinalizeService(ProjectRepository projectRepository, JobRepository jobRepository,
            TaskAttemptRepository taskAttemptRepository, TaskRepository taskRepository, ResultTransferRepository resultTransferRepository,
            OutputService outputService, ResultCandidateService resultCandidateService, S3PutProperties s3PutProperties, ObjectProvider<S3PutGateway> s3PutGatewayProvider, Clock clock) {
        this.projectRepository = projectRepository; this.jobRepository = jobRepository;
        this.taskAttemptRepository = taskAttemptRepository; this.taskRepository = taskRepository;
        this.resultTransferRepository = resultTransferRepository; this.outputService = outputService;
        this.resultCandidateService = resultCandidateService;
        this.s3PutProperties = s3PutProperties; this.s3PutGatewayProvider = s3PutGatewayProvider; this.clock = clock;
    }

    /** 외부 저장소 I/O 없이 영속 검증 근거와 현재 실행 권한을 같은 TX에서 확정한다. */
    @Transactional
    public CompleteOutputResponse finalizeNormal(long attemptId, UUID transferId, long workerId) {
        S3PutGateway gateway = requireEnabled();
        Locked context = lock(attemptId, transferId);
        var job = context.job(); var task = context.task(); var attempt = context.attempt(); var transfer = context.transfer();
        if (!attempt.getWorkerId().equals(workerId) || !Long.valueOf(attemptId).equals(task.getCurrentAttemptId())
                || attempt.getStopRequestedAt() != null || job.getStatus() == JobStatus.CANCELLED || job.getStatus() == JobStatus.CANCELLING)
            throw invalidOwnership();
        requireVerified(context, ResultTransfer.Purpose.NORMAL, gateway);
        if (transfer.getExecutionRound() != task.getExecutionRound() || attempt.getExecutionRound() != task.getExecutionRound()
                || !transfer.getInputFingerprint().equals(attempt.getInputFingerprint())
                || !transfer.getInputFingerprint().equals(RecoveryCredential.fingerprint(job, task)))
            throw new BusinessException(OutputErrorCode.RESULT_INPUT_MISMATCH);
        return outputService.completeVerifiedS3(attemptId, workerId, expected(transfer));
    }

    /** 복구 비밀값·실제 중단·기존 성공 우선 판정은 기존 후보 도메인이 담당한다. */
    @Transactional
    public ResultCandidateService.Decision finalizeCandidate(long attemptId, UUID transferId, String secret) {
        S3PutGateway gateway = requireEnabled();
        Locked context = lock(attemptId, transferId);
        requireVerified(context, ResultTransfer.Purpose.CANDIDATE, gateway);
        var transfer = context.transfer();
        return resultCandidateService.adoptVerifiedS3(attemptId, secret,
                new ResultCandidateRequest(transfer.getInputFingerprint(), transfer.getExecutionRound(),
                        transfer.getFileFormat(), transfer.getExpectedSize(), transfer.getWorkerWholeSha256()), expected(transfer));
    }

    private S3PutGateway requireEnabled() {
        S3PutGateway gateway = s3PutGatewayProvider.getIfAvailable();
        if (!s3PutProperties.testEnabled() || gateway == null) throw new BusinessException(OutputErrorCode.RESULT_TRANSFER_DISABLED);
        return gateway;
    }
    private record Locked(Job job, Task task, TaskAttempt attempt, ResultTransfer transfer) {}
    private Locked lock(long attemptId, UUID transferId) {
        var jobs = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobs.isEmpty()) throw invalidOwnership();
        long jobId = jobs.getFirst();
        long projectId = jobRepository.findProjectId(jobId).orElseThrow(this::invalidOwnership);
        var project = projectRepository.findByIdForUpdate(projectId).orElseThrow(this::invalidOwnership);
        if (project.isDeleting()) throw new BusinessException(ProjectErrorCode.PROJECT_DELETING);
        var job = jobRepository.findByIdForUpdate(jobId).orElseThrow(this::invalidOwnership);
        var attempt = taskAttemptRepository.findById(attemptId).orElseThrow(this::invalidOwnership);
        var task = taskRepository.findById(attempt.getTaskId()).orElseThrow(this::invalidOwnership);
        var transfer = resultTransferRepository.findById(transferId).orElseThrow(this::conflict);
        if (!transferId.equals(transfer.getId())) throw conflict();
        return new Locked(job, task, attempt, transfer);
    }
    private void requireVerified(Locked context, ResultTransfer.Purpose purpose, S3PutGateway gateway) {
        var transfer = context.transfer();
        if (transfer.getPurpose() != purpose || transfer.getState() != ResultTransfer.State.VERIFIED
                || !(transfer.hasPutAuthorization()||transfer.getUploadMode()==ResultTransfer.UploadMode.MULTIPART
                    &&transfer.getMultipartOperation()==ResultTransfer.MultipartOperation.COMPLETED&&transfer.getStorageTargetFingerprint()!=null&&transfer.getUploadAuthorizedUntil()!=null)
                || transfer.getAttemptId() != context.attempt().getId() || transfer.getTaskId() != context.task().getId()
                || !s3PutProperties.bucket().equals(transfer.getBucket())
                || !gateway.targetFingerprint().equals(transfer.getStorageTargetFingerprint())) throw conflict();
    }
    private RenderOutput expected(ResultTransfer transfer) {
        try {
            if (transfer.getUploadMode() != ResultTransfer.UploadMode.MULTIPART)
                return RenderOutput.verifiedS3(transfer, clock.instant());
            return transfer.getPurpose() == ResultTransfer.Purpose.CANDIDATE
                    ? RenderOutput.verifiedCandidateMultipartS3(transfer, clock.instant())
                    : RenderOutput.verifiedMultipartS3(transfer, clock.instant());
        }
        catch (IllegalArgumentException invalidEvidence) { throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT, invalidEvidence); }
    }

    private BusinessException conflict() { return new BusinessException(OutputErrorCode.OUTPUT_CONFLICT); }
    private BusinessException invalidOwnership() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
}
