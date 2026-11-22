package io.rendergrid.server.domain.project;

import io.rendergrid.server.domain.project.service.ProjectDeletionWorker;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectDeletionWorkerTest {
    @Test void slowCleanupDoesNotBlockTimerAndOneFailureDoesNotSkipOtherProjects() throws Exception {
        var projects = mock(ProjectRepository.class);
        var deletion = mock(ProjectDeletionService.class);
        var files = mock(JobDeletionRepository.class);
        var jobs = mock(JobDeletionService.class);
        when(projects.findDeletingIds()).thenReturn(List.of(1L, 2L));
        doThrow(new IOException("파일 정리 실패 주입")).when(deletion).progress(1L);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(call -> { started.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)); return null; }).when(deletion).progress(2L);
        var worker = new ProjectDeletionWorker(projects, deletion, files, jobs);
        try {
            worker.requestScan();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            worker.requestScan();
            verify(projects, times(1)).findDeletingIds();
            verify(deletion).progress(1L);
        } finally { release.countDown(); worker.destroy(); }
        verify(deletion, times(1)).progress(2L);
        verify(files).pendingCleanupIds(0);
    }
}
