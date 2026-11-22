package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.dto.ExecutionReportRequest;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.dto.MemoryUsage;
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
    private final OutputStorage outputStorage;

    public AttemptExecutionService(JobRepository jobRepository, TaskRepository taskRepository,
                                   TaskAttemptRepository taskAttemptRepository, Clock clock,
                                   OutputStorage outputStorage) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.clock = clock;
        this.outputStorage = outputStorage;
    }

    /**
     * 현재 실행의 관측 정보만 저장하며 Task 상태나 Lease는 변경하지 않는다.
     * 소유권 검사를 통과한 동일 보고는 최초 수신 시각을 유지하고, 내용이 바뀐 재전송은 거부한다.
     */
    @Transactional
    public void report(long attemptId, long workerId, ExecutionReportRequest request) {
        TaskAttempt attempt = lockOwnedAttempt(attemptId, workerId);
        if (attempt.getExecutionReportedAt() != null) {
            if (!Objects.equals(attempt.getExecutionDurationMillis(), request.durationMillis())
                    || !Objects.equals(attempt.getProcessExitCode(), request.exitCode())
                    || !Objects.equals(attempt.getFailureReason(), request.failureReason())
                    || !Objects.equals(attempt.getErrorMessage(), request.errorMessage())
                    || !Objects.equals(MemoryUsage.from(attempt), request.memoryUsage())) throw reportConflict();
            return;
        }
        if (request.memoryUsage() != null) request.memoryUsage().recordOn(attempt);
        attempt.recordExecution(request.durationMillis(), request.exitCode(), request.failureReason(), request.errorMessage(), clock.instant());
    }

    /**
     * Job 잠금을 유지한 트랜잭션에서 원본 로그를 복사하고 전송 후 소유권을 다시 검사한다.
     * 같은 바이트의 재전송은 허용하되 기존 로그를 덮어쓰지 않는다.
     * 저장 실패의 원인과 임시 파일 정리 실패를 함께 보존한다.
     */
    @Transactional(rollbackFor = IOException.class)
    public void storeLog(long attemptId, long workerId, InputStream input) throws IOException {
        lockOwnedAttempt(attemptId, workerId);
        Path temporary = outputStorage.createTemporaryLog(attemptId);
        try {
            Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
            lockOwnedAttempt(attemptId, workerId);
            Path target = outputStorage.logFile(attemptId);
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

    /**
     * 먼저 소속 Job을 잠근 후 Worker·현재 참조·활성 상태와 서버 시각 기준 Lease를 검사한다.
     * 종료된 실행의 관측 보고도 거부하며 취소 중인 Job에는 기록하지 않는다.
     */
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
