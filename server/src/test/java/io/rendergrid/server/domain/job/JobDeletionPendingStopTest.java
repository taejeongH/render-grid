package io.rendergrid.server.domain.job;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import io.rendergrid.server.domain.job.service.JobDeletionStorage;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JobDeletionPendingStopTest {
    @Test void completedJobWithUnconfirmedExecutionCannotDeleteGraphOrFiles() {
        JobRepository jobRepository = mock(JobRepository.class);
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        JobDeletionRepository jobDeletionRepository = mock(JobDeletionRepository.class);
        JobDeletionStorage jobDeletionStorage = mock(JobDeletionStorage.class);
        var service = new JobDeletionService(jobRepository, projectRepository, jobDeletionRepository,
                jobDeletionStorage, mock(PlatformTransactionManager.class));
        var now = Instant.parse("2026-11-06T00:00:00Z");
        var job = new Job(1L, "scene.blend", "Scene", 1, 1, JobStatus.COMPLETED, now, now, now);
        ReflectionTestUtils.setField(job, "id", 1L);
        when(jobRepository.findProjectId(1L)).thenReturn(Optional.of(1L));
        when(jobRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(job));
        when(jobDeletionRepository.currentStatus(1L)).thenReturn("COMPLETED");
        when(jobDeletionRepository.hasPendingStops(1L)).thenReturn(true);
        var failure = assertThrows(BusinessException.class, () -> service.delete(1L));
        assertEquals("JOB_EXECUTION_STOP_PENDING", failure.getErrorCode().getCode());
        verify(jobDeletionRepository, never()).deleteJobGraph(anyLong());
        verifyNoInteractions(jobDeletionStorage);
    }
}
