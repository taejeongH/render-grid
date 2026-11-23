package io.rendergrid.server.domain.job.service;
import io.rendergrid.server.common.config.TestPerformanceEvents;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.dto.*;
import io.rendergrid.server.domain.job.entity.*;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.service.SchedulingRequested;
import org.springframework.context.ApplicationEventPublisher;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.io.IOException;
import java.io.UncheckedIOException;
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
    private final MetadataAnalysisService metadataAnalysisService;
    private final TransactionTemplate transactionTemplate;
    private final ProjectRepository projectRepository;
    private final ApplicationEventPublisher applicationEventPublisher;

    public JobService(JobRepository jobRepository, TaskRepository taskRepository,
                      MetadataAnalysisService metadataAnalysisService, PlatformTransactionManager transactionManager,
                      ProjectRepository projectRepository, ApplicationEventPublisher applicationEventPublisher) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.metadataAnalysisService = metadataAnalysisService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.projectRepository = projectRepository;
        this.applicationEventPublisher = applicationEventPublisher;
    }

    /**
     * 프레임 범위와 실제 Scene을 검증한 뒤 Job과 프레임별 Task를 함께 등록한다.
     * 저장된 성공 결과로만 검증하고 Project Lock 안에서 삭제·재분석 결과 교체와 직렬화한다.
     */
    public CreatedJobResponse createJob(CreateJobRequest request) throws IOException {
        validateRequest(request);
        return transactionTemplate.execute(transactionStatus -> {
            projectRepository.findByIdForUpdate(request.projectId())
                    .orElseThrow(() -> new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND)).requireActive();
            try {
                var metadata = metadataAnalysisService.getScenes(request.projectId(), request.blendFile());
                if (metadata.scenes().stream().noneMatch(scene -> scene.name().equals(request.sceneName())))
                    throw new BusinessException(JOB_SCENE_NOT_FOUND);
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
            Instant createdAt = Instant.now();
            Job job = jobRepository.save(new Job(request.projectId(), request.blendFile(), request.sceneName(),
                    request.startFrame(), request.endFrame(), JobStatus.PENDING, createdAt, null, null));
            List<Task> tasks = new ArrayList<>();
            for (int frame = request.startFrame(); frame <= request.endFrame(); frame++) {
                tasks.add(new Task(job.getId(), frame, TaskStatus.PENDING, 1, 0, null, createdAt, createdAt));
            }
            taskRepository.saveAll(tasks);
            if (TestPerformanceEvents.enabled()) TestPerformanceEvents.afterCommit("job_committed", "jobId", job.getId());
            applicationEventPublisher.publishEvent(new SchedulingRequested());
            return new CreatedJobResponse(job.getId(), job.getStatus(), tasks.size());
        });
    }

    /**
     * Job 페이지와 상태별 Task 개수를 같은 스냅샷에서 조회해 진행률을 구성한다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageResponse<JobResponse> getJobs(Pageable pageable) {
        Page<Job> jobs = jobRepository.findAll(fixedPage(pageable, Sort.by(Sort.Direction.DESC, "id")));
        Map<Long, TaskCounts> taskCounts = getTaskCounts(jobs.getContent().stream().map(Job::getId).toList());
        return PageResponse.from(jobs.map(job -> JobResponse.from(job, taskCounts.get(job.getId()))));
    }

    /**
     * Job 정보와 해당 Task의 상태별 개수를 같은 스냅샷에서 조회한다.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JobResponse getJob(long jobId) {
        Job job = findJob(jobId);
        return JobResponse.from(job, getTaskCounts(List.of(jobId)).get(jobId));
    }

    // Task 상태 변경 측은 동일 트랜잭션에서 먼저 Job을 잠근 뒤 변경과 집계를 수행해야 한다.
    /**
     * 호출자가 Job을 잠근 기존 트랜잭션에 참여해 Task 변경과 Job 집계를 함께 확정한다.
     * JPQL 집계 전에 변경을 flush하여 영속성 컨텍스트의 Task 상태가 DB 집계에 반영되게 한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void aggregateJobStatus(long jobId) {
        Job job = jobRepository.findByIdForUpdate(jobId).orElseThrow(() -> new BusinessException(JOB_NOT_FOUND));
        taskRepository.flush();
        job.aggregateStatus(getTaskCounts(List.of(jobId)).get(jobId), Instant.now());
        if (TestPerformanceEvents.enabled() && job.getStatus() == JobStatus.COMPLETED) TestPerformanceEvents.afterCommit("job_completed", "jobId", jobId);
        applicationEventPublisher.publishEvent(new SchedulingRequested());
    }

    /**
     * Job 조회 실패를 공개 API의 도메인 오류로 구분한다.
     */
    private Job findJob(long jobId) {
        return jobRepository.findById(jobId).orElseThrow(() -> new BusinessException(JOB_NOT_FOUND));
    }

    /**
     * 여러 Job의 Task 개수를 한 집계 조회로 수집하고 없는 상태의 개수는 0으로 채운다.
     */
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

    /**
     * 페이지 크기 제한을 적용하고 클라이언트 정렬 대신 API가 정한 순서를 사용한다.
     */
    private Pageable fixedPage(Pageable pageable, Sort sort) {
        if (pageable.isUnpaged() || pageable.getPageSize() > 100) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        return PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort);
    }

    /**
     * 필수 입력과 Blender 지원 프레임 범위 및 양 끝을 포함한 최대 10,000프레임 제한을 검사한다.
     * 프레임 개수는 정수 뺄셈의 오버플로를 피하도록 넓은 타입으로 계산한다.
     */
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
