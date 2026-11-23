package io.rendergrid.server.domain.project.service;

import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(name = "rendergrid.projects.deletion-enabled", havingValue = "true", matchIfMissing = true)
public class ProjectDeletionWorker implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(ProjectDeletionWorker.class);
    private final ProjectRepository projectRepository;
    private final ProjectDeletionService projectDeletionService;
    private final JobDeletionRepository jobDeletionRepository;
    private final JobDeletionService jobDeletionService;
    private long afterJobId;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("project-deletion").factory());
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile boolean closed;

    public ProjectDeletionWorker(ProjectRepository projectRepository, ProjectDeletionService projectDeletionService,
            JobDeletionRepository jobDeletionRepository, JobDeletionService jobDeletionService) {
        this.projectRepository = projectRepository;
        this.projectDeletionService = projectDeletionService;
        this.jobDeletionRepository = jobDeletionRepository;
        this.jobDeletionService = jobDeletionService;
    }

    /** 재시작 후에도 DB의 삭제 기록을 재검사하며, 실행 중에는 같은 작업을 중복 적재하지 않는다. */
    @Scheduled(fixedDelayString = "${rendergrid.projects.deletion-delay:1s}")
    public void requestScan() {
        if (closed || !running.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                try { scan(); }
                finally { running.set(false); }
            });
        } catch (RejectedExecutionException failure) {
            running.set(false);
            if (!closed) throw failure;
        }
    }

    /** 파일 IO가 다른 주기 작업의 스레드를 점유하지 않도록 전용 단일 실행기에서 처리한다. */
    public synchronized void scan() {
        for (long projectId : projectRepository.findDeletingIds()) {
            try { projectDeletionService.progress(projectId); }
            catch (Exception failure) { log.error("Project 삭제 진행 실패. projectId={}", projectId, failure); }
        }
        var jobIds = jobDeletionRepository.pendingCleanupIds(afterJobId);
        for (long jobId : jobIds) {
            try { jobDeletionService.cleanupFiles(jobId); }
            catch (Exception failure) { log.error("승인된 Job 파일 정리 실패. jobId={}", jobId, failure); }
        }
        afterJobId = jobIds.size() < 64 ? 0 : jobIds.getLast();
    }

    @Override public void destroy() {
        closed = true;
        executor.shutdown();
        try { if (!executor.awaitTermination(5, TimeUnit.SECONDS)) executor.shutdownNow(); }
        catch (InterruptedException failure) { executor.shutdownNow(); Thread.currentThread().interrupt(); }
    }
}
