package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.output.service.ResultTransferFinalizeService;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResultTransferFinalizeServiceTest {
    @Test void disabledModeTouchesNeitherDomainNorStorage() {
        var projects=mock(ProjectRepository.class);var jobs=mock(JobRepository.class);var attempts=mock(TaskAttemptRepository.class);
        var tasks=mock(TaskRepository.class);var transfers=mock(ResultTransferRepository.class);var outputs=mock(OutputService.class);
        @SuppressWarnings("unchecked") ObjectProvider<S3PutGateway> provider=mock(ObjectProvider.class);
        var gateway=mock(S3PutGateway.class);when(provider.getIfAvailable()).thenReturn(gateway);
        var service=new ResultTransferFinalizeService(projects,jobs,attempts,tasks,transfers,outputs,mock(ResultCandidateService.class),
                new S3PutProperties(false,null,null,null,null,null,null,0),provider,Clock.systemUTC());
        assertEquals(OutputErrorCode.RESULT_TRANSFER_DISABLED,
                assertThrows(BusinessException.class,()->service.finalizeNormal(1,UUID.randomUUID(),2)).getErrorCode());
        verifyNoInteractions(projects,jobs,attempts,tasks,transfers,outputs,gateway);
    }
}
