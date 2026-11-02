package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.dto.ExecutionReportRequest;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AttemptExecutionService {
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final Clock clock;
    private final Path logsDirectory;

    public AttemptExecutionService(JobRepository jobRepository, TaskRepository taskRepository,
                                   TaskAttemptRepository taskAttemptRepository, Clock clock,
                                   RenderGridProperties renderGridProperties) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.clock = clock;
        logsDirectory = renderGridProperties.outputsDirectory().toAbsolutePath().normalize().resolve("attempt-logs");
    }

    @Transactional
    public void report(long attemptId, long workerId, ExecutionReportRequest request) {
        TaskAttempt attempt = lockOwnedAttempt(attemptId, workerId);
        if (attempt.getExecutionReportedAt() != null) {
            if (!Objects.equals(attempt.getExecutionDurationMillis(), request.durationMillis())
                    || !Objects.equals(attempt.getProcessExitCode(), request.exitCode())
                    || !Objects.equals(attempt.getFailureReason(), request.failureReason())
                    || !Objects.equals(attempt.getErrorMessage(), request.errorMessage())) throw reportConflict();
            return;
        }
        attempt.recordExecution(request.durationMillis(), request.exitCode(), request.failureReason(), request.errorMessage(), clock.instant());
    }

    @Transactional(rollbackFor = IOException.class)
    public void storeLog(long attemptId, long workerId, InputStream input) throws IOException {
        lockOwnedAttempt(attemptId, workerId);
        Files.createDirectories(logsDirectory);
        Path temporary = Files.createTempFile(logsDirectory, attemptId + "-", ".tmp");
        try {
            Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
            lockOwnedAttempt(attemptId, workerId);
            Path target = logsDirectory.resolve(attemptId + ".log");
            if (Files.exists(target)) {
                if (Files.mismatch(temporary, target) != -1) throw reportConflict();
            } else {
                Files.move(temporary, target);
            }
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(temporary); }
            catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
        Files.deleteIfExists(temporary);
    }

    private TaskAttempt lockOwnedAttempt(long attemptId, long workerId) {
        List<Long> jobIds = taskAttemptRepository.findJobIds(List.of(attemptId));
        if (jobIds.isEmpty()) throw invalidOwnership();
        Job job = jobRepository.findByIdForUpdate(jobIds.getFirst()).orElseThrow(this::invalidOwnership);
        TaskAttempt attempt = taskAttemptRepository.findById(attemptId).orElseThrow(this::invalidOwnership);
        Task task = taskRepository.findById(attempt.getTaskId()).orElseThrow(this::invalidOwnership);
        if ((job.getStatus() != JobStatus.PENDING && job.getStatus() != JobStatus.RUNNING)
                || !attempt.getWorkerId().equals(workerId) || !Long.valueOf(attemptId).equals(task.getCurrentAttemptId())
                || task.getStatus() != TaskStatus.RUNNING || !attempt.isActive()
                || !attempt.getLeaseExpiresAt().isAfter(clock.instant())) throw invalidOwnership();
        return attempt;
    }

    private BusinessException invalidOwnership() { return new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID); }
    private BusinessException reportConflict() { return new BusinessException(TaskErrorCode.TASK_EXECUTION_REPORT_CONFLICT); }
}
