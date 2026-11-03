package io.rendergrid.server.domain.job.service;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.dto.*;
import io.rendergrid.server.domain.job.entity.*;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import org.springframework.data.domain.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static io.rendergrid.server.domain.job.exception.JobErrorCode.*;

@Service
public class JobService {
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final BlenderMetadataAnalyzer blenderMetadataAnalyzer;
    private final TransactionTemplate transactionTemplate;
    private final ProjectRepository projectRepository;

    public JobService(JobRepository jobRepository, TaskRepository taskRepository,
                      BlenderMetadataAnalyzer blenderMetadataAnalyzer, PlatformTransactionManager transactionManager,
                      ProjectRepository projectRepository) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.blenderMetadataAnalyzer = blenderMetadataAnalyzer;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.projectRepository = projectRepository;
    }

    public CreatedJobResponse createJob(CreateJobRequest request) throws IOException {
        validateRequest(request);
        // 외부 프로세스 분석 중에는 DB 트랜잭션을 열어 두지 않는다.
        var metadata = blenderMetadataAnalyzer.analyze(request.projectId(), request.blendFile());
        if (metadata.scenes().stream().noneMatch(scene -> scene.name().equals(request.sceneName()))) {
            throw new BusinessException(JOB_SCENE_NOT_FOUND);
        }
        return transactionTemplate.execute(transactionStatus -> {
            projectRepository.findByIdForUpdate(request.projectId())
                    .orElseThrow(() -> new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND));
            Instant createdAt = Instant.now();
            Job job = jobRepository.save(new Job(request.projectId(), request.blendFile(), request.sceneName(),
                    request.startFrame(), request.endFrame(), JobStatus.PENDING, createdAt, null, null));
            List<Task> tasks = new ArrayList<>();
            for (int frame = request.startFrame(); frame <= request.endFrame(); frame++) {
                tasks.add(new Task(job.getId(), frame, TaskStatus.PENDING, 1, 0, null, createdAt, createdAt));
            }
            taskRepository.saveAll(tasks);
            return new CreatedJobResponse(job.getId(), job.getStatus(), tasks.size());
        });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageResponse<JobResponse> getJobs(Pageable pageable) {
        Page<Job> jobs = jobRepository.findAll(fixedPage(pageable, Sort.by(Sort.Direction.DESC, "id")));
        Map<Long, TaskCounts> taskCounts = getTaskCounts(jobs.getContent().stream().map(Job::getId).toList());
        return PageResponse.from(jobs.map(job -> JobResponse.from(job, taskCounts.get(job.getId()))));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JobResponse getJob(long jobId) {
        Job job = findJob(jobId);
        return JobResponse.from(job, getTaskCounts(List.of(jobId)).get(jobId));
    }

    // Task 상태 변경 측은 동일 트랜잭션에서 먼저 Job을 잠근 뒤 변경과 집계를 수행해야 한다.
    @Transactional(propagation = Propagation.MANDATORY)
    public void aggregateJobStatus(long jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseThrow(() -> new BusinessException(JOB_NOT_FOUND));
        taskRepository.flush();
        job.aggregateStatus(getTaskCounts(List.of(jobId)).get(jobId), Instant.now());
    }

    private Job findJob(long jobId) {
        return jobRepository.findById(jobId).orElseThrow(() -> new BusinessException(JOB_NOT_FOUND));
    }

    private Map<Long, TaskCounts> getTaskCounts(List<Long> jobIds) {
        Map<Long, EnumMap<TaskStatus, Long>> counts = new HashMap<>();
        for (Long jobId : jobIds) counts.put(jobId, new EnumMap<>(TaskStatus.class));
        if (!jobIds.isEmpty()) {
            for (TaskRepository.StatusCount statusCount : taskRepository.countByJobIds(jobIds)) {
                counts.get(statusCount.getJobId()).put(statusCount.getStatus(), statusCount.getTaskCount());
            }
        }
        Map<Long, TaskCounts> result = new HashMap<>();
        counts.forEach((jobId, values) -> result.put(jobId, new TaskCounts(
                values.getOrDefault(TaskStatus.PENDING, 0L), values.getOrDefault(TaskStatus.RUNNING, 0L),
                values.getOrDefault(TaskStatus.COMPLETED, 0L), values.getOrDefault(TaskStatus.FAILED, 0L),
                values.getOrDefault(TaskStatus.CANCELLED, 0L))));
        return result;
    }

    private Pageable fixedPage(Pageable pageable, Sort sort) {
        if (pageable.isUnpaged() || pageable.getPageSize() > 100) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        return PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort);
    }

    private void validateRequest(CreateJobRequest request) {
        if (request == null || request.projectId() == null || request.projectId() <= 0
                || request.blendFile() == null || request.blendFile().isBlank()
                || request.sceneName() == null || request.sceneName().isBlank()
                || request.startFrame() == null || request.endFrame() == null) {
            throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        }
        long frameCount = (long) request.endFrame() - request.startFrame() + 1;
        if (request.startFrame() < -1048574 || request.endFrame() > 1048574 || frameCount < 1 || frameCount > 10000) {
            throw new BusinessException(JOB_FRAME_RANGE_INVALID);
        }
    }
}
