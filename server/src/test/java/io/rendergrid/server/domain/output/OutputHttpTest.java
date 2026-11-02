package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.InternalApiAuthenticationFilter;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.OutputController;
import io.rendergrid.server.domain.output.dto.CompleteOutputRequest;
import io.rendergrid.server.domain.output.dto.CompleteOutputResponse;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OutputHttpTest {
    OutputService outputService = mock(OutputService.class);
    MockMvc mvc;
    static final String BASE = "/api/v1/internal/attempts/30";

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new OutputController(outputService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new InternalApiAuthenticationFilter(new WorkerProperties("test-token", Duration.ofSeconds(60))))
                .build();
    }

    @Test void bindsBinaryUploadAndCompletionAndReturnsDocumentedResponses() throws Exception {
        byte[] png = OutputValidatorTest.png();
        doAnswer(invocation -> {
            assertArrayEquals(png, invocation.<InputStream>getArgument(2).readAllBytes());
            return null;
        }).when(outputService).upload(eq(30L), eq(1L), any());
        mvc.perform(put(BASE + "/output").servletPath(BASE + "/output")
                .header("Authorization", "Bearer test-token").header("X-Worker-Id", "1")
                .contentType("application/octet-stream").content(png)).andExpect(status().isCreated());
        when(outputService.complete(30, 1, new CompleteOutputRequest("PNG")))
                .thenReturn(new CompleteOutputResponse(20, TaskStatus.COMPLETED));
        mvc.perform(post(BASE + "/complete").servletPath(BASE + "/complete")
                .header("Authorization", "Bearer test-token").header("X-Worker-Id", "1")
                .contentType("application/json").content("{\"fileFormat\":\"PNG\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.taskId").value(20))
                .andExpect(jsonPath("$.status").value("COMPLETED")).andExpect(jsonPath("$.storagePath").doesNotExist());
    }

    @Test void rejectsMissingAuthenticationMalformedHeadersAndFormat() throws Exception {
        mvc.perform(put(BASE + "/output").servletPath(BASE + "/output")
                .header("X-Worker-Id", "1").contentType("application/octet-stream").content(new byte[]{1}))
                .andExpect(status().isUnauthorized());
        for (String workerId : List.of("0", "-1", "1.5", "9223372036854775808", "abc")) {
            mvc.perform(put(BASE + "/output").header("Authorization", "Bearer test-token")
                    .header("X-Worker-Id", workerId).contentType("application/octet-stream").content(new byte[]{1}))
                    .andExpect(status().isBadRequest());
        }
        for (String body : List.of("{}", "null", "[]", "{\"fileFormat\":null}", "{\"fileFormat\":12}",
                "{\"fileFormat\":\"JPEG\"}", "{\"fileFormat\":\"png\"}")) {
            mvc.perform(post(BASE + "/complete").header("Authorization", "Bearer test-token").header("X-Worker-Id", "1")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(outputService);
    }

    @Test void returnsBusinessErrorAndHidesInfrastructureFailure() throws Exception {
        when(outputService.complete(30, 1, new CompleteOutputRequest("PNG")))
                .thenThrow(new BusinessException(OutputErrorCode.OUTPUT_NOT_UPLOADED));
        mvc.perform(post(BASE + "/complete").header("Authorization", "Bearer test-token").header("X-Worker-Id", "1")
                .contentType("application/json").content("{\"fileFormat\":\"PNG\"}"))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("OUTPUT_NOT_UPLOADED"));
        doThrow(new IOException("서버 내부 파일 경로"))
                .when(outputService).complete(30, 1, new CompleteOutputRequest("PNG"));
        mvc.perform(post(BASE + "/complete").header("Authorization", "Bearer test-token").header("X-Worker-Id", "1")
                .contentType("application/json").content("{\"fileFormat\":\"PNG\"}"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(content().string(not(containsString("파일 경로"))));
    }
}
