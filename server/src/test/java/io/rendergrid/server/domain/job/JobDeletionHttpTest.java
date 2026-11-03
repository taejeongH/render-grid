package io.rendergrid.server.domain.job;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.job.controller.JobDeletionController;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class JobDeletionHttpTest {
    @Test void returnsEmpty204AndCommonErrorsWithoutLeakingInfrastructureDetails() throws Exception {
        JobDeletionService jobDeletionService = mock(JobDeletionService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new JobDeletionController(jobDeletionService))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(delete("/api/v1/jobs/1")).andExpect(status().isNoContent()).andExpect(content().string(""));
        verify(jobDeletionService).delete(1);
        doThrow(new BusinessException(JobErrorCode.JOB_DELETE_NOT_ALLOWED)).when(jobDeletionService).delete(2);
        mvc.perform(delete("/api/v1/jobs/2")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_DELETE_NOT_ALLOWED"));
        doThrow(new IOException("비공개 파일 경로")).when(jobDeletionService).delete(3);
        mvc.perform(delete("/api/v1/jobs/3")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("비공개 파일 경로"))));
        doThrow(new BusinessException(CommonErrorCode.INVALID_REQUEST)).when(jobDeletionService).delete(0);
        mvc.perform(delete("/api/v1/jobs/0")).andExpect(status().isBadRequest());
        mvc.perform(delete("/api/v1/jobs/x")).andExpect(status().isBadRequest());
    }
}
