package io.rendergrid.server.domain.job.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository.DeletionFile;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static io.rendergrid.server.domain.job.exception.JobErrorCode.JOB_DELETE_NOT_ALLOWED;

@Service
public class JobDeletionService {
    private final JobRepository jobRepository;
    private final ProjectRepository projectRepository;
    private final JobDeletionRepository jobDeletionRepository;
    private final JobDeletionStorage jobDeletionStorage;
    private final TransactionTemplate transactionTemplate;

    public JobDeletionService(JobRepository jobRepository, ProjectRepository projectRepository,
                              JobDeletionRepository jobDeletionRepository, JobDeletionStorage jobDeletionStorage,
                              PlatformTransactionManager transactionManager) {
        this.jobRepository = jobRepository;
        this.projectRepository = projectRepository;
        this.jobDeletionRepository = jobDeletionRepository;
        this.jobDeletionStorage = jobDeletionStorage;
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void delete(long jobId) throws IOException {
        if (jobId <= 0) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        try {
            transactionTemplate.executeWithoutResult(status -> deleteDatabase(jobId));
            transactionTemplate.executeWithoutResult(status -> {
                List<DeletionFile> files = jobDeletionRepository.lockFiles(jobId);
                for (DeletionFile file : files) {
                    try { jobDeletionStorage.delete(file.storageKind(), file.relativePath()); }
                    catch (IOException failure) { throw new UncheckedIOException(failure); }
                }
                jobDeletionRepository.clearFiles(jobId);
            });
        } catch (UncheckedIOException failure) { throw failure.getCause(); }
    }

    private void deleteDatabase(long jobId) {
        Job candidate = jobRepository.findById(jobId).orElse(null);
        if (candidate == null) return;
        // 같은 프로젝트의 생성·삭제를 직렬화한 뒤 Job 잠금 아래 재실행과 경합한다.
        var project = projectRepository.findByIdForUpdate(candidate.getProjectId()).orElse(null);
        Job job = jobRepository.findByIdForUpdate(jobId).orElse(null);
        if (job == null) return;
        // 앞서 읽은 엔티티가 잠금 대기 중 변경됐을 수 있어 DB 상태를 다시 읽는다.
        String status = jobDeletionRepository.currentStatus(jobId);
        if (!List.of(JobStatus.COMPLETED.name(), JobStatus.PARTIALLY_COMPLETED.name(),
                JobStatus.FAILED.name(), JobStatus.CANCELLED.name()).contains(status)) {
            throw new BusinessException(JOB_DELETE_NOT_ALLOWED);
        }
        List<Long> attemptIds = jobDeletionRepository.attemptIds(jobId);
        for (long attemptId : attemptIds) {
            jobDeletionRepository.remember(jobId, "OUTPUT", "attempt-results/" + attemptId);
            jobDeletionRepository.remember(jobId, "OUTPUT", "attempt-logs/" + attemptId + ".log");
            try {
                for (String path : jobDeletionStorage.temporaryLogs(attemptId)) jobDeletionRepository.remember(jobId, "OUTPUT", path);
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }
        for (String path : jobDeletionRepository.outputPaths(jobId)) jobDeletionRepository.remember(jobId, "OUTPUT", path);
        jobDeletionRepository.deleteJobGraph(jobId);
        if (project != null && !jobDeletionRepository.hasProjectJobs(project.getId())) {
            Path archive = Path.of(project.getArchivePath());
            if (archive.getParent() == null) throw new IllegalStateException("프로젝트 보관 경로가 올바르지 않습니다.");
            jobDeletionRepository.remember(jobId, "PROJECT", archive.getParent().toString().replace('\\', '/'));
            jobDeletionRepository.deleteProject(project.getId());
        }
    }

}
