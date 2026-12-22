package io.rendergrid.server.domain.project.service;

import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.repository.ProjectDeletionRepository;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import io.rendergrid.server.domain.job.service.JobDeletionStorage;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 삭제 접수와 실제 정리를 분리한다. 사용자 요청 없이 Project를 자동 삭제하지 않는다. */
@Service
public class ProjectDeletionService {
    private final ProjectRepository projectRepository;
    private final ProjectDeletionRepository projectDeletionRepository;
    private final JobRepository jobRepository;
    private final JobDeletionRepository jobDeletionRepository;
    private final JobDeletionService jobDeletionService;
    private final JobDeletionStorage jobDeletionStorage;
    private final TaskCancellationService taskCancellationService;
    private final ProjectAnalysisUseService projectAnalysisUseService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public ProjectDeletionService(ProjectRepository projectRepository, ProjectDeletionRepository projectDeletionRepository,
            JobRepository jobRepository, JobDeletionRepository jobDeletionRepository, JobDeletionService jobDeletionService,
            JobDeletionStorage jobDeletionStorage, TaskCancellationService taskCancellationService,
            ProjectAnalysisUseService projectAnalysisUseService, PlatformTransactionManager transactionManager, Clock clock) {
        this.projectRepository = projectRepository;
        this.projectDeletionRepository = projectDeletionRepository;
        this.jobRepository = jobRepository;
        this.jobDeletionRepository = jobDeletionRepository;
        this.jobDeletionService = jobDeletionService;
        this.jobDeletionStorage = jobDeletionStorage;
        this.taskCancellationService = taskCancellationService;
        this.projectAnalysisUseService = projectAnalysisUseService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** Project 다음 Job ID 순으로 Lock을 걸고 삭제 표시와 취소를 원자적으로 접수한다. */
    @Transactional(propagation = Propagation.NEVER)
    public boolean request(long projectId) {
        synchronized (ProjectPreviewLocks.forProject(projectId)) {
            return requestUnderLock(projectId);
        }
    }

    private boolean requestUnderLock(long projectId) {
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            var project = projectRepository.findByIdForUpdate(projectId).orElse(null);
            if (project == null) return false;
            project.requestDeletion(clock.instant());
            for (long jobId : jobRepository.findProjectJobIds(projectId)) {
                var job = jobRepository.findByIdForUpdate(jobId).orElseThrow();
                if (job.getStatus() == JobStatus.PENDING || job.getStatus() == JobStatus.RUNNING) taskCancellationService.cancel(jobId);
            }
            return true;
        }));
    }

    /** 종료 확인 전에는 파일을 보존한다. DB에서 먼저 승인한 파일 목록만 커밋 후 정리한다. */
    @Transactional(propagation = Propagation.NEVER)
    public void progress(long projectId) throws IOException {
        if (projectRepository.findById(projectId).filter(project -> project.isDeleting()).isEmpty()) return;
        projectAnalysisUseService.cancel(projectId);
        boolean prepared;
        synchronized (ProjectPreviewLocks.forProject(projectId)) {
            prepared = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                var project = projectRepository.findByIdForUpdate(projectId).orElse(null);
                if (project == null || !project.isDeleting() || projectAnalysisUseService.count(projectId) > 0) return false;
                if (project.isDeletionPrepared()) return true;
                if (!jobDeletionService.prepareProjectDeletion(projectId)) return false;
                projectDeletionRepository.deleteMetadata(projectId);
                Path archive = Path.of(project.getArchivePath());
                if (archive.getParent() == null) throw new IllegalStateException("프로젝트 보관 경로가 올바르지 않습니다.");
                projectDeletionRepository.remember(projectId, archive.getParent().toString().replace('\\', '/'));
                project.prepareDeletion();
                return true;
            }));
        }
        if (!prepared) return;
        for (long jobId : jobDeletionRepository.projectCleanupIds(projectId)) jobDeletionService.cleanupFiles(jobId);
        try {
            transactionTemplate.executeWithoutResult(status -> {
                for (var file : projectDeletionRepository.lockFiles(projectId)) {
                    try { jobDeletionStorage.delete(file.storageKind(), file.relativePath()); }
                    catch (IOException failure) { throw new UncheckedIOException(failure); }
                }
                projectDeletionRepository.clear(projectId);
            });
        } catch (UncheckedIOException failure) { throw failure.getCause(); }
        // 파일 정리 중 Project Lock을 유지하지 않아 상태 조회와 반복 삭제 접수를 막지 않는다.
        transactionTemplate.executeWithoutResult(status -> {
            var project = projectRepository.findByIdForUpdate(projectId).orElse(null);
            if (project != null && project.isDeletionPrepared() && projectDeletionRepository.isEmpty(projectId)
                    && jobDeletionRepository.projectCleanupIds(projectId).isEmpty()) projectRepository.delete(project);
        });
    }
}
