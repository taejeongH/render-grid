package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.InternalApiAuthenticationFilter;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.ResultTransferPutController;
import io.rendergrid.server.domain.output.dto.ResultTransferPutResponse;
import io.rendergrid.server.domain.output.service.ResultTransferPutService;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ResultTransferPutHttpTest {
    private final ResultTransferPutService resultTransferPutService = mock(ResultTransferPutService.class);
    private MockMvc mvc;
    private static final String BASE = "/api/v1/internal/attempts/1/result-transfers";
    private static final String BODY = "{\"purpose\":\"NORMAL\",\"inputFingerprint\":\"" + "b".repeat(64)
            + "\",\"executionRound\":1,\"fileFormat\":\"EXR\",\"fileSize\":3,\"sha256\":\"" + "a".repeat(64) + "\"}";
    @BeforeEach void start() {
        mvc = MockMvcBuilders.standaloneSetup(new ResultTransferPutController(resultTransferPutService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new InternalApiAuthenticationFilter(new WorkerProperties("test-token", Duration.ofSeconds(60)))).build();
    }
    @Test void requiresInternalAuthentication() throws Exception {
        mvc.perform(post(BASE).servletPath(BASE).header("X-Worker-Id", "2").contentType("application/json").content(BODY))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(resultTransferPutService);
    }
    @Test void returnsNoStorePutContractAndRoutesReissue() throws Exception {
        UUID id = UUID.randomUUID();
        when(resultTransferPutService.issue(eq(1L), eq(2L), isNull(), any(), any()))
                .thenReturn(new ResultTransferPutResponse(id, "PUT", URI.create("http://127.0.0.1:9/test"), Map.of(), Instant.now().plusSeconds(30)));
        mvc.perform(post(BASE).servletPath(BASE).header("Authorization", "Bearer test-token").header("X-Worker-Id", "2")
                .contentType("application/json").content(BODY)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.mode").value("PUT"))
                .andExpect(jsonPath("$.secretKey").doesNotExist());
        mvc.perform(post(BASE + "/" + id + "/put-url").servletPath(BASE + "/" + id + "/put-url").header("Authorization", "Bearer test-token").header("X-Worker-Id", "2")
                .contentType("application/json").content(BODY)).andExpect(status().isOk());
        verify(resultTransferPutService).issue(eq(1L), eq(2L), isNull(), any(), eq(id));
    }
    @Test void refusesWorkerSuppliedStorageTargetsAndInvalidMetadata() throws Exception {
        for (String field : new String[]{"bucket", "key", "endpoint", "uploadUrl"}) {
            String body = BODY.substring(0, BODY.length()-1) + ",\"" + field + "\":\"arbitrary\"}";
            mvc.perform(post(BASE).servletPath(BASE).header("Authorization", "Bearer test-token").header("X-Worker-Id", "2")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        mvc.perform(post(BASE).header("Authorization", "Bearer test-token").header("X-Worker-Id", "2")
                .contentType("application/json").content(BODY.replace("\"fileSize\":3", "\"fileSize\":0")))
                .andExpect(status().isBadRequest());
        mvc.perform(post(BASE).servletPath(BASE).header("Authorization", "Bearer test-token")
                .contentType("application/json").content(BODY)).andExpect(status().isBadRequest());
        verifyNoInteractions(resultTransferPutService);
    }
    @Test void candidateUsesRecoveryCredentialRatherThanWorkerId() throws Exception {
        when(resultTransferPutService.issue(eq(1L), isNull(), eq("test-recovery"), any(), isNull()))
                .thenReturn(new ResultTransferPutResponse(UUID.randomUUID(), "PUT", URI.create("http://127.0.0.1:9/test"), Map.of(), Instant.now()));
        mvc.perform(post(BASE).servletPath(BASE).header("Authorization", "Bearer test-token").header("X-Recovery-Secret", "test-recovery")
                .contentType("application/json").content(BODY.replace("NORMAL", "CANDIDATE"))).andExpect(status().isOk());
    }
}
