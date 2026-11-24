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
            requireActiveProject(request.projectId());
            requireScenes(request.projectId(), request.blendFile(), List.of(request.sceneName()));
            CreatedJobResponse created = persistJob(request, Instant.now());
            applicationEventPublisher.publishEvent(new SchedulingRequested());
            return created;
        });
    }

    /** 모든 입력을 먼저 검증한 뒤 한 Project Lock과 트랜잭션 안에서 전부 저장하거나 전부 취소한다. */
    public BatchCreatedJobsResponse createJobs(BatchCreateJobRequest request) throws IOException {
        List<CreateJobRequest> inputs = validateBatch(request);
        return transactionTemplate.execute(transactionStatus -> {
            requireActiveProject(request.projectId());
            // Project Lock을 유지한 채 성공 결과를 한 번 읽어 모든 Scene을 같은 스냅샷으로 검증한다.
            requireScenes(request.projectId(), request.blendFile(), inputs.stream().map(CreateJobRequest::sceneName).toList());
            Instant createdAt = Instant.now();
            List<BatchCreatedJobsResponse.CreatedSceneJob> jobs = new ArrayList<>();
            long totalTasks = 0;
            for (CreateJobRequest input : inputs) {
                CreatedJobResponse created = persistJob(input, createdAt);
                jobs.add(new BatchCreatedJobsResponse.CreatedSceneJob(input.sceneName(), created.jobId(), created.status(), created.totalTasks()));
                totalTasks += created.totalTasks();
            }
            // 저장 도중 실패하면 이 지점에 도달하지 않으며, 커밋 실패 시에도 소비자는 이벤트를 실행하지 않는다.
            applicationEventPublisher.publishEvent(new SchedulingRequested());
            return new BatchCreatedJobsResponse(List.copyOf(jobs), totalTasks);
        });
    }

    /** 삭제 표시와 결과 교체가 생성 중 끼어들지 않도록 기존 Project 우선 Lock 순서를 유지한다. */
    private void requireActiveProject(long projectId) {
        projectRepository.findByIdForUpdate(projectId)
                .orElseThrow(() -> new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND)).requireActive();
    }

    /** 저장된 성공 결과만 읽는다. 재분석 대기·실패 중에도 이전 성공 결과를 사용할 수 있다. */
    private void requireScenes(long projectId, String blendFile, List<String> sceneNames) {
        try {
            var metadata = metadataAnalysisService.getScenes(projectId, blendFile);
            Set<String> available = new HashSet<>(metadata.scenes().stream().map(scene -> scene.name()).toList());
            if (!available.containsAll(sceneNames)) throw new BusinessException(JOB_SCENE_NOT_FOUND);
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    /** 외부 트랜잭션 안에서 기존 초기 상태의 Job과 프레임별 Task를 만든다. 여기서 별도 커밋하지 않는다. */
    private CreatedJobResponse persistJob(CreateJobRequest request, Instant createdAt) {
        Job job = jobRepository.save(new Job(request.projectId(), request.blendFile(), request.sceneName(),
                request.startFrame(), request.endFrame(), JobStatus.PENDING, createdAt, null, null, request.outputPrefix()));
        List<Task> tasks = new ArrayList<>();
        for (int frame = request.startFrame(); frame <= request.endFrame(); frame++) {
            tasks.add(new Task(job.getId(), frame, TaskStatus.PENDING, 1, 0, null, createdAt, createdAt));
        }
        taskRepository.saveAll(tasks);
        if (TestPerformanceEvents.enabled()) TestPerformanceEvents.afterCommit("job_committed", "jobId", job.getId());
        return new CreatedJobResponse(job.getId(), job.getStatus(), tasks.size());
    }

    /** Scene 수와 합계 제한은 메타데이터 조회·DB 저장 전에 검사하며 Scene 이름을 자동 정규화하지 않는다. */
    private List<CreateJobRequest> validateBatch(BatchCreateJobRequest request) {
        if (request == null || request.scenes() == null) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        if (request.scenes().isEmpty() || request.scenes().size() > 10) throw new BusinessException(JOB_BATCH_SCENE_LIMIT_EXCEEDED);
        Set<String> names = new HashSet<>();
        List<CreateJobRequest> inputs = new ArrayList<>();
        long totalTasks = 0;
        for (var scene : request.scenes()) {
            if (scene == null) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
            CreateJobRequest input = new CreateJobRequest(request.projectId(), request.blendFile(), scene.sceneName(), scene.startFrame(), scene.endFrame(), scene.outputPrefix());
            validateRequest(input);
            if (!names.add(scene.sceneName())) throw new BusinessException(JOB_BATCH_DUPLICATE_SCENE);
            totalTasks += (long) scene.endFrame() - scene.startFrame() + 1;
            if (totalTasks > 10000) throw new BusinessException(JOB_BATCH_TASK_LIMIT_EXCEEDED);
            inputs.add(input);
        }
        return List.copyOf(inputs);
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
        String prefix = request.outputPrefix();
        if (prefix != null && !prefix.isEmpty() && (!prefix.matches("[A-Za-z0-9_-]{1,64}")
                || prefix.toUpperCase(Locale.ROOT).matches("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]"))) {
            throw new BusinessException(JOB_OUTPUT_PREFIX_INVALID);
        }
        long frameCount = (long) request.endFrame() - request.startFrame() + 1;
        if (request.startFrame() < -1048574 || request.endFrame() > 1048574 || frameCount < 1 || frameCount > 10000) {
            throw new BusinessException(JOB_FRAME_RANGE_INVALID);
        }
    }
}
