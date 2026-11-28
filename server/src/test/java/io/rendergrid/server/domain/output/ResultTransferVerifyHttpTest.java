package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.InternalApiAuthenticationFilter;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.ResultTransferVerifyController;
import io.rendergrid.server.domain.output.dto.ResultTransferVerifyResponse;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.service.ResultTransferVerifyService;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ResultTransferVerifyHttpTest {
    private final ResultTransferVerifyService resultTransferVerifyService = mock(ResultTransferVerifyService.class);
    private final UUID transferId = UUID.randomUUID();
    private MockMvc mvc;
    private String path() { return "/api/v1/internal/attempts/1/result-transfers/" + transferId + "/verify"; }
    @BeforeEach void start() {
        mvc = MockMvcBuilders.standaloneSetup(new ResultTransferVerifyController(resultTransferVerifyService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new InternalApiAuthenticationFilter(new WorkerProperties("test-token", Duration.ofSeconds(60)))).build();
    }
    @Test void requiresCommonAuthenticationAndReturnsOnlyVerificationState() throws Exception {
        mvc.perform(post(path()).servletPath(path()).contentType("application/json").content("{\"versionId\":\"v1\"}"))
                .andExpect(status().isUnauthorized());
        when(resultTransferVerifyService.verify(1L, transferId, 2L, null, "v1"))
                .thenReturn(new ResultTransferVerifyResponse(transferId, ResultTransfer.State.VERIFIED, "v1", "VERIFIED"));
        mvc.perform(post(path()).servletPath(path()).header("Authorization", "Bearer test-token").header("X-Worker-Id", "2")
                .contentType("application/json").content("{\"versionId\":\"v1\"}"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.state").value("VERIFIED")).andExpect(jsonPath("$.bucket").doesNotExist());
    }
    @Test void rejectsMissingVersionsAndAnyWorkerStorageTargetBeforeService() throws Exception {
        for (String body : new String[]{"{}", "{\"versionId\":null}", "{\"versionId\":\"\"}", "{\"versionId\":\"null\"}",
                "{\"versionId\":\"v1\",\"bucket\":\"arbitrary\"}", "{\"versionId\":\"v1\",\"key\":\"arbitrary\"}",
                "{\"versionId\":\"v1\",\"endpoint\":\"arbitrary\"}"}) {
            mvc.perform(post(path()).servletPath(path()).header("Authorization", "Bearer test-token").header("X-Worker-Id", "2")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(resultTransferVerifyService);
    }
}
