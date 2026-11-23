package io.rendergrid.server.domain.metadata;

import io.rendergrid.server.common.config.*;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.metadata.exception.MetadataErrorCode;
import io.rendergrid.server.domain.metadata.controller.MetadataController;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.*;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.unit.DataSize;
import org.springframework.core.io.ResourceLoader;
import java.time.Duration;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MetadataApiTest {
    @TempDir Path directory;

    @Test
    void returnsTimeoutAndInfrastructureErrorsWithoutExposingInternalDetails() throws Exception {
        var blenderMetadataAnalyzer = mock(BlenderMetadataAnalyzer.class);
        var mvc = MockMvcBuilders.standaloneSetup(new MetadataController(blenderMetadataAnalyzer))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(blenderMetadataAnalyzer.analyze(1L, "main.blend")).thenThrow(new BusinessException(MetadataErrorCode.METADATA_ANALYSIS_TIMEOUT));
        mvc.perform(get("/api/v1/projects/1/scenes").param("blendFile", "main.blend"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("METADATA_ANALYSIS_TIMEOUT"));
        doThrow(new java.io.IOException("테스트 내부 경로 /secret/blender")).when(blenderMetadataAnalyzer).analyze(1L, "main.blend");
        mvc.perform(get("/api/v1/projects/1/scenes").param("blendFile", "main.blend"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(jsonPath("$.message").value("서버 내부 오류가 발생했습니다."));
    }

    @Test
    void delegatesSceneListRequestToAnalyzer() throws Exception {
        var blenderMetadataAnalyzer = mock(BlenderMetadataAnalyzer.class);
        when(blenderMetadataAnalyzer.analyze(1L, "scenes/main.blend")).thenReturn(new SceneMetadataResponse(List.of(
                new SceneMetadataResponse.Scene("Main", 1, 120), new SceneMetadataResponse.Scene("Preview", 5, 20)), List.of()));
        var mvc = MockMvcBuilders.standaloneSetup(new MetadataController(blenderMetadataAnalyzer))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/projects/1/scenes").param("blendFile", "scenes/main.blend"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.scenes.length()").value(2))
                .andExpect(jsonPath("$.scenes[1].startFrame").value(5)).andExpect(jsonPath("$.diagnostics").isEmpty());
        verify(blenderMetadataAnalyzer).analyze(1L, "scenes/main.blend");
    }

    @Test
    void rejectsUnselectedPathsBeforeLoadingScriptOrStartingBlender() throws Exception {
        Path files = Files.createDirectories(directory.resolve("project/files/scenes"));
        Files.writeString(files.resolve("main.blend"), "테스트 파일");
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        when(projectRepository.findById(1L)).thenReturn(Optional.of(new Project("sample", "project/archive.zip", Instant.now())));
        var projectStorage = new ProjectStorage(new RenderGridProperties(directory, directory, directory, "blender"),
                new ProjectUploadProperties(DataSize.ofBytes(1000), DataSize.ofBytes(1000), 10));
        var projectService = new ProjectService(projectRepository, projectStorage, mock(PlatformTransactionManager.class));
        var resourceLoader = mock(ResourceLoader.class);
        var blenderMetadataAnalyzer = new BlenderMetadataAnalyzer(new RenderGridProperties(directory, directory, directory, "blender"),
                new MetadataProperties(Duration.ofSeconds(60), "classpath:/metadata/analyze.py"), projectService, resourceLoader, MetadataUseFixture.create());
        var mvc = MockMvcBuilders.standaloneSetup(new MetadataController(blenderMetadataAnalyzer))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        for (String path : new String[]{"", "../main.blend", "/main.blend", "scenes/../scenes/main.blend", "missing.blend",
                "scenes\\main.blend", "scenes/MAIN.blend", "C:/secret.blend"}) {
            mvc.perform(get("/api/v1/projects/1/scenes").param("blendFile", path))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("PROJECT_BLEND_SELECTION_INVALID"));
        }
        mvc.perform(get("/api/v1/projects/1/scenes")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/projects/2/scenes").param("blendFile", "scenes/main.blend"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PROJECT_NOT_FOUND"));
        verifyNoInteractions(resourceLoader);
    }
}
