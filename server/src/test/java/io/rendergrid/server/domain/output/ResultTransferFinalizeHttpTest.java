package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.InternalApiAuthenticationFilter;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.ResultTransferFinalizeController;
import io.rendergrid.server.domain.output.dto.CompleteOutputResponse;
import io.rendergrid.server.domain.output.service.ResultTransferFinalizeService;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ResultTransferFinalizeHttpTest {
    @Test void candidateRequiresRecoverySecretAndWorkerHeaderCannotReplaceIt() throws Exception {
        String adopt=path.replace("/finalize","/adopt");
        mvc.perform(post(adopt).servletPath(adopt).header("Authorization","Bearer test-token").header("X-Worker-Id","2"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(resultTransferFinalizeService);
        when(resultTransferFinalizeService.finalizeCandidate(anyLong(),any(),eq("test-secret"))).thenReturn(new ResultCandidateService.Decision("ACCEPTED"));
        mvc.perform(post(adopt).servletPath(adopt).header("Authorization","Bearer test-token").header("X-Recovery-Secret","test-secret"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.status").value("ACCEPTED"));
    }
    private final ResultTransferFinalizeService resultTransferFinalizeService = mock(ResultTransferFinalizeService.class);
    private final String path = "/api/v1/internal/attempts/1/result-transfers/" + UUID.randomUUID() + "/finalize";
    private MockMvc mvc;
    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new ResultTransferFinalizeController(resultTransferFinalizeService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new InternalApiAuthenticationFilter(new WorkerProperties("test-token", Duration.ofSeconds(60)))).build();
    }
    @Test void requiresAuthenticationAndReturnsOnlyCompletedIdentityWithoutCaching() throws Exception {
        mvc.perform(post(path).servletPath(path).header("X-Worker-Id", "2")).andExpect(status().isUnauthorized());
        when(resultTransferFinalizeService.finalizeNormal(anyLong(), any(), eq(2L)))
                .thenReturn(new CompleteOutputResponse(3L, TaskStatus.COMPLETED));
        mvc.perform(post(path).servletPath(path).header("Authorization", "Bearer test-token").header("X-Worker-Id", "2"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.taskId").value(3)).andExpect(jsonPath("$.bucket").doesNotExist());
    }
    @Test void rejectsAnyWorkerResultClaimAndInvalidWorkerBeforeService() throws Exception {
        for (String body : new String[]{"{\"versionId\":\"v\"}", "{\"sha256\":\"a\"}", "{\"bucket\":\"b\"}", "{\"key\":\"k\"}"})
            mvc.perform(post(path).servletPath(path).header("Authorization", "Bearer test-token").header("X-Worker-Id", "2")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        mvc.perform(post(path).servletPath(path).header("Authorization", "Bearer test-token").header("X-Worker-Id", "0"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(resultTransferFinalizeService);
    }
}
