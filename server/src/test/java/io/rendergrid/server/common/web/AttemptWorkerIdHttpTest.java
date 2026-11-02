package io.rendergrid.server.common.web;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.OutputController;
import io.rendergrid.server.domain.output.dto.CompleteOutputResponse;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.task.controller.AttemptExecutionController;
import io.rendergrid.server.domain.task.controller.TaskAssignmentController;
import io.rendergrid.server.domain.task.controller.TaskCancellationController;
import io.rendergrid.server.domain.task.controller.TaskFailureController;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.domain.task.service.AttemptExecutionService;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.task.service.TaskFailureService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AttemptWorkerIdHttpTest {
    private final TaskAssignmentService taskAssignmentService = mock(TaskAssignmentService.class);
    private final AttemptExecutionService attemptExecutionService = mock(AttemptExecutionService.class);
    private final OutputService outputService = mock(OutputService.class);
    private final TaskFailureService taskFailureService = mock(TaskFailureService.class);
    private final TaskCancellationService taskCancellationService = mock(TaskCancellationService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(
                new TaskAssignmentController(taskAssignmentService),
                new AttemptExecutionController(attemptExecutionService),
                new OutputController(outputService),
                new TaskFailureController(taskFailureService),
                new TaskCancellationController(taskCancellationService))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"start", "execution", "log", "output", "complete", "fail", "cancelled"})
    void rejectsMalformedOrMissingHeaderBeforeCallingServices(String endpoint) throws Exception {
        for (String workerId : List.of("", "0", "000", "-1", "+1", " 1", "1 ", " ", "abc", "1.0",
                "١", "１", "9223372036854775808")) {
            mvc.perform(attemptRequest(endpoint, "30").header("X-Worker-Id", workerId))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        mvc.perform(attemptRequest(endpoint, "30"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        verifyNoServiceInteractions();
    }

    @ParameterizedTest
    @ValueSource(strings = {"start", "execution", "log", "output", "complete", "fail", "cancelled"})
    void rejectsInvalidAttemptIdBeforeCallingServices(String endpoint) throws Exception {
        for (String attemptId : List.of("0", "-1", "abc", "1.0", "9223372036854775808")) {
            mvc.perform(attemptRequest(endpoint, attemptId).header("X-Worker-Id", "1"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        verifyNoServiceInteractions();
    }

    @ParameterizedTest
    @ValueSource(strings = {"start", "execution", "log", "output", "complete", "fail", "cancelled"})
    void forwardsAcceptedWorkerIdsAndPreservesSuccessStatus(String endpoint) throws Exception {
        for (String workerId : List.of("1", "00000000000000000000001", "9223372036854775807")) {
            reset(taskAssignmentService, attemptExecutionService, outputService, taskFailureService, taskCancellationService);
            long parsedWorkerId = Long.parseLong(workerId);
            when(outputService.complete(eq(30L), eq(parsedWorkerId), any()))
                    .thenReturn(new CompleteOutputResponse(20, TaskStatus.COMPLETED));
            int expectedStatus = endpoint.equals("output") ? 201 : endpoint.equals("complete") ? 200 : 204;
            mvc.perform(attemptRequest(endpoint, "30").header("X-Worker-Id", workerId))
                    .andExpect(status().is(expectedStatus));
            switch (endpoint) {
                case "start" -> verify(taskAssignmentService).start(30, parsedWorkerId);
                case "execution" -> verify(attemptExecutionService).report(eq(30L), eq(parsedWorkerId), any());
                case "log" -> verify(attemptExecutionService).storeLog(eq(30L), eq(parsedWorkerId), any());
                case "output" -> verify(outputService).upload(eq(30L), eq(parsedWorkerId), any());
                case "complete" -> verify(outputService).complete(eq(30L), eq(parsedWorkerId), any());
                case "fail" -> verify(taskFailureService).fail(eq(30L), eq(parsedWorkerId), any());
                case "cancelled" -> verify(taskCancellationService).confirm(30, parsedWorkerId);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"start", "execution", "log", "output", "complete", "fail", "cancelled"})
    void preservesServiceOwnershipConflict(String endpoint) throws Exception {
        BusinessException failure = new BusinessException(TaskErrorCode.TASK_OWNERSHIP_INVALID);
        doThrow(failure).when(taskAssignmentService).start(30, 1);
        doThrow(failure).when(attemptExecutionService).report(eq(30L), eq(1L), any());
        doThrow(failure).when(attemptExecutionService).storeLog(eq(30L), eq(1L), any());
        doThrow(failure).when(outputService).upload(eq(30L), eq(1L), any());
        doThrow(failure).when(outputService).complete(eq(30L), eq(1L), any());
        doThrow(failure).when(taskFailureService).fail(eq(30L), eq(1L), any());
        doThrow(failure).when(taskCancellationService).confirm(30, 1);
        mvc.perform(attemptRequest(endpoint, "30").header("X-Worker-Id", "0001"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TASK_OWNERSHIP_INVALID"))
                .andExpect(jsonPath("$.message").value("현재 실행 소유권이 유효하지 않습니다."));
    }

    private void verifyNoServiceInteractions() {
        verifyNoInteractions(taskAssignmentService, attemptExecutionService, outputService,
                taskFailureService, taskCancellationService);
    }

    private MockHttpServletRequestBuilder attemptRequest(String endpoint, String attemptId) {
        boolean binary = endpoint.equals("log") || endpoint.equals("output");
        MockHttpServletRequestBuilder builder = request(binary ? HttpMethod.PUT : HttpMethod.POST,
                "/api/v1/internal/attempts/" + attemptId + "/" + endpoint);
        if (binary) return builder.contentType("application/octet-stream").content(new byte[]{1});
        return switch (endpoint) {
            case "execution" -> builder.contentType("application/json").content("{\"durationMillis\":1,\"exitCode\":0}");
            case "complete" -> builder.contentType("application/json").content("{\"fileFormat\":\"PNG\"}");
            case "fail" -> builder.contentType("application/json").content("{\"failureReason\":\"RENDER_ERROR\"}");
            default -> builder;
        };
    }
}
