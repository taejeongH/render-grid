package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.dto.AttemptResponse;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class AttemptQueryService {
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final Path logsDirectory;

    public AttemptQueryService(JobRepository jobRepository, TaskRepository taskRepository,
                               TaskAttemptRepository taskAttemptRepository, RenderGridProperties renderGridProperties) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        logsDirectory = renderGridProperties.outputsDirectory().toAbsolutePath().normalize().resolve("attempt-logs");
    }

    /**
     * 요청 Job에 속한 Task인지 확인한 뒤 실행 주기를 가로질러 누적 시도 순번의 역순으로 조회한다.
     */
    public PageResponse<AttemptResponse> getAttempts(long jobId, long taskId, Pageable pageable) {
        validateTask(jobId, taskId);
        return PageResponse.from(taskAttemptRepository.findByTaskId(taskId,
                PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), Sort.by(Sort.Direction.DESC, "attemptNumber")))
                .map(AttemptResponse::from));
    }

    /**
     * Job·Task·Attempt 소속을 검증하고 원본을 변경하지 않은 채 최근 최대 64 KiB를 반환한다.
     * 앞부분이 잘리면 UTF-8 연속 바이트를 건너뛰며 아직 보관하지 않은 로그는 별도 오류로 구분한다.
     */
    public LogResponse getLog(long jobId, long taskId, long attemptId) throws IOException {
        if (attemptId <= 0) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        validateTask(jobId, taskId);
        taskAttemptRepository.findById(attemptId).filter(attempt -> attempt.getTaskId().equals(taskId))
                .orElseThrow(() -> new BusinessException(TaskErrorCode.ATTEMPT_NOT_FOUND));
        Path logPath = logsDirectory.resolve(attemptId + ".log");
        if (Files.isSymbolicLink(logsDirectory)) throw new IOException("로그 디렉터리는 심볼릭 링크일 수 없습니다.");
        try (SeekableByteChannel channel = Files.newByteChannel(logPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            long offset = Math.max(0, size - 65536);
            channel.position(offset);
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(size, 65536));
            while (buffer.hasRemaining() && channel.read(buffer) != -1) { }
            buffer.flip();
            // 잘린 UTF-8 문자의 연속 바이트는 건너뛴다.
            if (offset > 0) while (buffer.hasRemaining() && (buffer.get(buffer.position()) & 0xc0) == 0x80) buffer.get();
            return new LogResponse(StandardCharsets.UTF_8.decode(buffer).toString(), offset > 0);
        } catch (NoSuchFileException missing) {
            throw new BusinessException(TaskErrorCode.ATTEMPT_LOG_NOT_FOUND, missing);
        }
    }

    /**
     * 다른 Job의 Task 이력을 요청한 경우 해당 Job의 Task가 없는 것으로 처리한다.
     */
    private void validateTask(long jobId, long taskId) {
        if (jobId <= 0 || taskId <= 0) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        if (!jobRepository.existsById(jobId)) throw new BusinessException(JobErrorCode.JOB_NOT_FOUND);
        taskRepository.findById(taskId).filter(task -> task.getJobId().equals(jobId))
                .orElseThrow(() -> new BusinessException(TaskErrorCode.TASK_NOT_FOUND));
    }

    public record LogResponse(String text, boolean truncated) { }
}
