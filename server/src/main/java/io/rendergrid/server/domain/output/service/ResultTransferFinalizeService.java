package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.CompleteOutputResponse;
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
    private final S3PutProperties s3PutProperties;
    private final ObjectProvider<S3PutGateway> s3PutGatewayProvider;
    private final Clock clock;

    public ResultTransferFinalizeService(ProjectRepository projectRepository, JobRepository jobRepository,
            TaskAttemptRepository taskAttemptRepository, TaskRepository taskRepository, ResultTransferRepository resultTransferRepository,
            OutputService outputService, S3PutProperties s3PutProperties, ObjectProvider<S3PutGateway> s3PutGatewayProvider, Clock clock) {
        this.projectRepository = projectRepository; this.jobRepository = jobRepository;
        this.taskAttemptRepository = taskAttemptRepository; this.taskRepository = taskRepository;
        this.resultTransferRepository = resultTransferRepository; this.outputService = outputService;
        this.s3PutProperties = s3PutProperties; this.s3PutGatewayProvider = s3PutGatewayProvider; this.clock = clock;
    }

    /** 외부 저장소 I/O 없이 영속 검증 근거와 현재 실행 권한을 같은 TX에서 확정한다. */
    @Transactional
    public CompleteOutputResponse finalizeNormal(long attemptId, UUID transferId, long workerId) {
        S3PutGateway gateway = s3PutGatewayProvider.getIfAvailable();
        if (!s3PutProperties.testEnabled() || gateway == null) throw new BusinessException(OutputErrorCode.RESULT_TRANSFER_DISABLED);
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
        if (!attempt.getWorkerId().equals(workerId) || !Long.valueOf(attemptId).equals(task.getCurrentAttemptId())
                || attempt.getStopRequestedAt() != null || job.getStatus() == JobStatus.CANCELLED || job.getStatus() == JobStatus.CANCELLING)
            throw invalidOwnership();
        if (transfer.getPurpose() != ResultTransfer.Purpose.NORMAL || transfer.getState() != ResultTransfer.State.VERIFIED
                || !transfer.hasPutAuthorization()
                || transfer.getAttemptId() != attemptId || transfer.getTaskId() != task.getId()
                || !s3PutProperties.bucket().equals(transfer.getBucket())
                || !gateway.targetFingerprint().equals(transfer.getStorageTargetFingerprint())) throw conflict();
        if (transfer.getExecutionRound() != task.getExecutionRound() || attempt.getExecutionRound() != task.getExecutionRound()
                || !transfer.getInputFingerprint().equals(attempt.getInputFingerprint())
                || !transfer.getInputFingerprint().equals(RecoveryCredential.fingerprint(job, task)))
            throw new BusinessException(OutputErrorCode.RESULT_INPUT_MISMATCH);
        RenderOutput expected;
        try { expected = RenderOutput.verifiedS3(transfer, clock.instant()); }
        catch (IllegalArgumentException invalidEvidence) { throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT, invalidEvidence); }
        return outputService.completeVerifiedS3(attemptId, workerId, expected);
    }

    private BusinessException conflict() { return new BusinessException(OutputErrorCode.OUTPUT_CONFLICT); }
    private BusinessException invalidOwnership() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
}
