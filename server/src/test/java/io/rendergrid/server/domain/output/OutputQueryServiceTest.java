package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutputQueryServiceTest {
    JobRepository jobRepository = mock(JobRepository.class);
    RenderOutputRepository renderOutputRepository = mock(RenderOutputRepository.class);
    OutputQueryService outputQueryService = new OutputQueryService(jobRepository, renderOutputRepository);

    @Test void validatesJobAndHidesUnconfirmedFrames() {
        assertEquals("INVALID_REQUEST", assertThrows(BusinessException.class, () -> outputQueryService.list(0)).getErrorCode().getCode());
        assertEquals("JOB_NOT_FOUND", assertThrows(BusinessException.class, () -> outputQueryService.list(9)).getErrorCode().getCode());
        verifyNoInteractions(renderOutputRepository);
        when(jobRepository.existsById(10L)).thenReturn(true);
        when(renderOutputRepository.findConfirmedByJobIdAndFrame(10, 5)).thenReturn(Optional.empty());
        assertEquals("OUTPUT_NOT_FOUND", assertThrows(BusinessException.class, () -> outputQueryService.get(10, 5)).getErrorCode().getCode());
    }
}
