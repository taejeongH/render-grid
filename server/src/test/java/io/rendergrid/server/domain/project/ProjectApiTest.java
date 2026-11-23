package io.rendergrid.server.domain.project;

import io.rendergrid.server.common.config.ProjectUploadProperties;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.project.controller.ProjectController;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectService;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.domain.project.service.ProjectStorage;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.sql.SQLException;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ProjectApiTest {
    @TempDir Path directory;
    ProjectRepository projects;
    PlatformTransactionManager manager;
    ProjectStorage storage;
    MockMvc mvc;

    @BeforeEach
    void setup() {
        projects = mock(ProjectRepository.class);
        when(projects.findByIdForUpdate(anyLong())).thenAnswer(invocation -> projects.findById(invocation.getArgument(0)));
        manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        storage = new ProjectStorage(new RenderGridProperties(directory, directory, directory, "blender"),
                new ProjectUploadProperties(DataSize.ofBytes(10000), DataSize.ofBytes(10000), 10));
        mvc = MockMvcBuilders.standaloneSetup(new ProjectController(new ProjectService(projects, storage, manager), mock(ProjectDeletionService.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test void projectDeletionIsAcceptedWhilePresentAndIdempotentAfterRemoval() throws Exception {
        var deletion = mock(ProjectDeletionService.class);
        when(deletion.request(1L)).thenReturn(true, true, false);
        var api = MockMvcBuilders.standaloneSetup(new ProjectController(mock(ProjectService.class), deletion))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        api.perform(delete("/api/v1/projects/1")).andExpect(status().isAccepted());
        api.perform(delete("/api/v1/projects/1")).andExpect(status().isAccepted());
        api.perform(delete("/api/v1/projects/1")).andExpect(status().isNoContent());
        api.perform(delete("/api/v1/projects/0")).andExpect(status().isBadRequest());
        verify(deletion, times(3)).request(1L);
    }

    private void assertEmpty() throws IOException {
        try (var children = Files.list(directory)) { assertEquals(0, children.count()); }
    }

    @Test
    void uploadsListsReadsAndDownloadsRetainedProject() throws Exception {
        byte[] bytes = ProjectStorageTest.zip("scene/main.blend", "test.blend", "textures/color.png");
        when(projects.saveAndFlush(any())).thenAnswer(invocation -> {
            Project project = invocation.getArgument(0);
            var id = Project.class.getDeclaredField("id");
            id.setAccessible(true);
            id.set(project, 1L);
            when(projects.findById(1L)).thenReturn(Optional.of(project));
            when(projects.findAll(any(Sort.class))).thenReturn(List.of(project));
            return project;
        });
        mvc.perform(multipart("/api/v1/projects").file(ProjectStorageTest.upload(bytes)))
                .andExpect(status().isCreated()).andExpect(header().string("Location", "/api/v1/projects/1"))
                .andExpect(jsonPath("$.id").value(1)).andExpect(jsonPath("$.blendFiles[0]").value("scene/main.blend"))
                .andExpect(jsonPath("$.archivePath").doesNotExist());
        mvc.perform(get("/api/v1/projects")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("sample.zip"));
        mvc.perform(get("/api/v1/projects/1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.blendFiles[1]").value("test.blend"));
        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/v1/internal/projects/1/archive")).andExpect(status().isOk())
                    .andExpect(content().contentType("application/zip")).andExpect(content().bytes(bytes));
        }
        verify(manager, times(3)).commit(any());
    }

    @Test
    void doesNotRegisterInvalidProjectsAndReturnsStructuredErrors() throws Exception {
        mvc.perform(multipart("/api/v1/projects").file(ProjectStorageTest.upload(new byte[]{1, 2})))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("PROJECT_INVALID_ARCHIVE"));
        verifyNoInteractions(projects);
        assertEmpty();
        mvc.perform(multipart("/api/v1/projects")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(get("/api/v1/projects/123")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROJECT_NOT_FOUND"));
        mvc.perform(get("/api/v1/projects/not-an-id")).andExpect(status().isBadRequest());
    }

    @Test
    void returns413ForSizeLimits() throws Exception {
        mvc.perform(multipart("/api/v1/projects").file(new MockMultipartFile("file", "sample.zip", "application/zip", new byte[10001])))
                .andExpect(status().isPayloadTooLarge()).andExpect(jsonPath("$.code").value("PROJECT_LIMIT_EXCEEDED"));
        verifyNoInteractions(projects);
        assertEmpty();
        var service = mock(ProjectService.class);
        when(service.uploadProject(any())).thenThrow(new MaxUploadSizeExceededException(10000));
        MockMvc servletLimit = MockMvcBuilders.standaloneSetup(new ProjectController(service, mock(ProjectDeletionService.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        servletLimit.perform(multipart("/api/v1/projects").file(ProjectStorageTest.upload(new byte[]{1})))
                .andExpect(status().isPayloadTooLarge()).andExpect(jsonPath("$.code").value("UPLOAD_LIMIT_EXCEEDED"));
    }

    @Test
    void distinguishesMissingAndInvalidFilenamesWithoutChangingValidation() throws Exception {
        byte[] bytes = ProjectStorageTest.zip("main.blend");
        var missingName = new MockMultipartFile("file", "sample.zip", "application/zip", bytes) {
            @Override public String getOriginalFilename() { return null; }
        };
        mvc.perform(multipart("/api/v1/projects").file(missingName))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("PROJECT_FILENAME_REQUIRED"))
                .andExpect(jsonPath("$.message").value("업로드 파일 이름이 필요합니다."));
        for (String name : new String[]{"", "sample.blend", "folder/", "bad\nname.zip", "a".repeat(252) + ".zip"}) {
            mvc.perform(multipart("/api/v1/projects").file(new MockMultipartFile("file", name, "application/zip", bytes)))
                    .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("PROJECT_INVALID_FILENAME"))
                    .andExpect(jsonPath("$.message").value("255자 이하의 .zip 파일 이름을 사용해야 합니다."));
        }
        verifyNoInteractions(projects);
        assertEmpty();
    }

    @Test
    void returnsSpecificCodesForArchiveValidationFailures() throws Exception {
        for (var scenario : Map.of(
                "PROJECT_INVALID_ARCHIVE", new byte[0],
                "PROJECT_BLEND_FILE_NOT_FOUND", ProjectStorageTest.zip("textures/color.png"),
                "PROJECT_INVALID_ARCHIVE_PATH", ProjectStorageTest.zip("../main.blend"),
                "PROJECT_ARCHIVE_PATH_CONFLICT", ProjectStorageTest.zip("main.blend", "MAIN.blend")).entrySet()) {
            mvc.perform(multipart("/api/v1/projects").file(ProjectStorageTest.upload(scenario.getValue())))
                    .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value(scenario.getKey()));
            assertEmpty();
        }
        verifyNoInteractions(projects);
    }

    @Test
    void cleansFilesOnDatabaseWriteAndCommitFailures() throws Exception {
        for (boolean commitFailure : new boolean[]{false, true}) {
            reset(projects, manager);
            when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            RuntimeException expectedFailure;
            if (commitFailure) {
                when(projects.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
                expectedFailure = new TransactionException("테스트 커밋 실패", new SQLException("테스트 원본 DB 오류")) {};
                doThrow(expectedFailure).when(manager).commit(any());
            } else {
                expectedFailure = new DataAccessResourceFailureException("테스트 DB 저장 실패", new SQLException("테스트 원본 DB 오류"));
                when(projects.saveAndFlush(any())).thenThrow(expectedFailure);
            }
            mvc.perform(multipart("/api/v1/projects").file(ProjectStorageTest.upload(ProjectStorageTest.zip("main.blend"))))
                    .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                    .andExpect(result -> assertSame(expectedFailure, result.getResolvedException()));
            assertEmpty();
        }
    }

    @Test
    void deniesArchiveAccessOutsideStorageWithoutExposingPaths() throws Exception {
        when(projects.findById(1L)).thenReturn(Optional.of(new Project("sample.zip", "../secret.zip", Instant.now())));
        mvc.perform(get("/api/v1/internal/projects/1/archive")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("서버 내부 오류가 발생했습니다."));
    }

}
