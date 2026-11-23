package io.rendergrid.server.domain.metadata;

import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.metadata.exception.MetadataErrorCode;
import io.rendergrid.server.domain.metadata.controller.MetadataController;
import io.rendergrid.server.domain.metadata.dto.MetadataAnalysisResponse;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MetadataApiTest {
    @Test void acceptsDurableRequestAndReadsStateWithoutExecutingBlender() throws Exception {
        var service = mock(MetadataAnalysisService.class);
        var pending = new MetadataAnalysisResponse(1, "PENDING", 0, null, null, false, null, null, Instant.now(), null);
        when(service.request(7, "a.blend", false)).thenReturn(pending);
        when(service.status(7, "a.blend")).thenReturn(pending);
        var mvc = MockMvcBuilders.standaloneSetup(new MetadataController(service)).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post("/api/v1/projects/7/analyses").param("blendFile", "a.blend"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("PENDING"));
        mvc.perform(get("/api/v1/projects/7/analyses").param("blendFile", "a.blend"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.attempts").value(0));
        verify(service).request(7, "a.blend", false);
        verify(service).status(7, "a.blend");
        verifyNoMoreInteractions(service);
    }

    @Test void returnsStoredScenesAndRejectsMissingResult() throws Exception {
        var service = mock(MetadataAnalysisService.class);
        when(service.getScenes(1, "a.blend")).thenReturn(new SceneMetadataResponse(List.of(new SceneMetadataResponse.Scene("Scene", 1, 120)), List.of()));
        when(service.getScenes(1, "b.blend")).thenThrow(new BusinessException(MetadataErrorCode.METADATA_NOT_READY));
        var mvc = MockMvcBuilders.standaloneSetup(new MetadataController(service)).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/projects/1/scenes").param("blendFile", "a.blend"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.scenes[0].endFrame").value(120));
        mvc.perform(get("/api/v1/projects/1/scenes").param("blendFile", "b.blend"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("METADATA_NOT_READY"));
        mvc.perform(post("/api/v1/projects/1/analyses")).andExpect(status().isBadRequest());
    }

    @Test void doesNotExposeInfrastructureDetails() throws Exception {
        var service = mock(MetadataAnalysisService.class);
        when(service.status(1, "a.blend")).thenThrow(new java.io.IOException("테스트 내부 경로 /secret/path"));
        var mvc = MockMvcBuilders.standaloneSetup(new MetadataController(service)).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/projects/1/analyses").param("blendFile", "a.blend"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.message").value("서버 내부 오류가 발생했습니다."));
    }
}
