package io.rendergrid.server.domain.job.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository.DeletionFile;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectPreviewLocks;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static io.rendergrid.server.domain.job.exception.JobErrorCode.JOB_DELETE_NOT_ALLOWED;
import static io.rendergrid.server.domain.job.exception.JobErrorCode.JOB_EXECUTION_STOP_PENDING;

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

    /**
     * 종료 Job의 DB 삭제와 파일 정리를 별도 트랜잭션으로 순서대로 실행한다.
     * DB 삭제와 함께 정리 목록을 먼저 영속화하므로 파일 삭제 실패 후 같은 요청으로 정리를 재개할 수 있다.
     * 이미 없는 Job도 남아 있는 정리 목록은 처리하며 기존 트랜잭션 안에서는 호출하지 않는다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public void delete(long jobId) throws IOException {
        if (jobId <= 0) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        try {
            Long projectId = jobRepository.findProjectId(jobId).orElse(null);
            if (projectId != null) {
                synchronized (ProjectPreviewLocks.forProject(projectId)) {
                    transactionTemplate.executeWithoutResult(status -> deleteDatabase(jobId, projectId));
                }
            }
            cleanupFiles(jobId);
        } catch (UncheckedIOException failure) { throw failure.getCause(); }
    }

    /** 이미 승인된 삭제의 영속 파일 목록만 재시도한다. Job 상태나 새 삭제 요청을 만들지 않는다. */
    public void cleanupFiles(long jobId) {
        transactionTemplate.executeWithoutResult(status -> {
            List<DeletionFile> files = jobDeletionRepository.lockFiles(jobId);
            for (DeletionFile file : files) {
                try { jobDeletionStorage.delete(file.storageKind(), file.relativePath()); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            }
            jobDeletionRepository.clearFiles(jobId);
        });
    }

    /** Project Lock을 가진 삭제 실행이 모든 Job의 종료를 확인한 뒤 DB 그래프와 파일 목록을 함께 처리한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean prepareProjectDeletion(long projectId) {
        List<Long> jobIds = jobRepository.findProjectJobIds(projectId);
        List<Job> lockedJobs = new ArrayList<>();
        for (long jobId : jobIds) lockedJobs.add(jobRepository.findByIdForUpdate(jobId).orElseThrow());
        for (Job job : lockedJobs) {
            long jobId = job.getId();
            if (!List.of("COMPLETED", "PARTIALLY_COMPLETED", "FAILED", "CANCELLED")
                    .contains(jobDeletionRepository.currentStatus(jobId)) || jobDeletionRepository.hasPendingStops(jobId)) return false;
        }
        // Project와 모든 Job의 Lock을 이미 유지하므로 같은 행의 잠금 조회를 반복하지 않는다.
        for (Job job : lockedJobs) deleteLockedJob(job);
        return true;
    }

    /**
     * Project 다음 Job 순서로 잠그고 최신 종료 상태를 확인한 뒤 참조 그래프를 삭제한다.
     * Attempt 결과·로그·임시 로그와 확정 결과 경로를 정리 목록에 남긴다.
     * Project는 마지막 Job 삭제 후에도 보존하며 파일 삭제는 이후 단계로 미룬다.
     */
    private void deleteDatabase(long jobId, long expectedProjectId) {
        Long projectId = jobRepository.findProjectId(jobId).orElse(null);
        if (projectId == null) return;
        if (projectId != expectedProjectId) throw new IllegalStateException("Job 소유 프로젝트가 변경되었습니다.");
        // 같은 프로젝트의 생성·삭제를 직렬화한 뒤 Job 잠금 아래 재실행과 경합한다.
        projectRepository.findByIdForUpdate(projectId);
        Job job = jobRepository.findByIdForUpdate(jobId).orElse(null);
        if (job == null) return;
        deleteLockedJob(job);
    }

    /** 이미 확보한 Project·Job Lock 안에서 최신 상태를 재검사하고 파일 목록과 DB 삭제를 함께 확정한다. */
    private void deleteLockedJob(Job job) {
        long jobId = job.getId();
        // 앞서 읽은 엔티티가 잠금 대기 중 변경됐을 수 있어 DB 상태를 다시 읽는다.
        String status = jobDeletionRepository.currentStatus(jobId);
        if (!List.of(JobStatus.COMPLETED.name(), JobStatus.PARTIALLY_COMPLETED.name(),
                JobStatus.FAILED.name(), JobStatus.CANCELLED.name()).contains(status)) {
            throw new BusinessException(JOB_DELETE_NOT_ALLOWED);
        }
        if (jobDeletionRepository.hasPendingStops(jobId)) throw new BusinessException(JOB_EXECUTION_STOP_PENDING);
        List<Long> attemptIds = jobDeletionRepository.attemptIds(jobId);
        for (long attemptId : attemptIds) {
            try {
                for (String path : jobDeletionStorage.attemptCleanupPaths(attemptId)) jobDeletionRepository.remember(jobId, job.getProjectId(), "OUTPUT", path);
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }
        for (String path : jobDeletionRepository.outputPaths(jobId)) jobDeletionRepository.remember(jobId, job.getProjectId(), "OUTPUT", path);
        jobDeletionRepository.retainResultTransfers(jobId, job.getProjectId());
        jobDeletionRepository.deleteJobGraph(jobId);
    }

}
