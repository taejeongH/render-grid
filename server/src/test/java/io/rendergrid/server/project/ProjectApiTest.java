package io.rendergrid.server.project;

import io.rendergrid.server.RenderGridProperties;
import io.rendergrid.server.persistence.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.domain.Sort;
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
        manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        storage = new ProjectStorage(new RenderGridProperties(directory, directory, directory, "blender"),
                new ProjectUploadProperties(DataSize.ofBytes(10000), DataSize.ofBytes(10000), 10));
        mvc = MockMvcBuilders.standaloneSetup(new ProjectController(new ProjectService(projects, storage, manager)))
                .setControllerAdvice(new ProjectErrorHandler(), new ProjectMultipartErrorHandler()).build();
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
        verify(manager).commit(any());
    }

    @Test
    void doesNotRegisterInvalidProjectsAndReturnsStructuredErrors() throws Exception {
        mvc.perform(multipart("/api/v1/projects").file(ProjectStorageTest.upload(new byte[]{1, 2})))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("PROJECT_INVALID"));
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
        when(service.upload(any())).thenThrow(new MaxUploadSizeExceededException(10000));
        MockMvc servletLimit = MockMvcBuilders.standaloneSetup(new ProjectController(service))
                .setControllerAdvice(new ProjectErrorHandler(), new ProjectMultipartErrorHandler()).build();
        servletLimit.perform(multipart("/api/v1/projects").file(ProjectStorageTest.upload(new byte[]{1})))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void cleansFilesOnDatabaseWriteAndCommitFailures() throws Exception {
        for (boolean commitFailure : new boolean[]{false, true}) {
            reset(projects, manager);
            when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
            if (commitFailure) {
                when(projects.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));
                doThrow(new TransactionException("테스트 커밋 실패") {}).when(manager).commit(any());
            } else {
                when(projects.saveAndFlush(any())).thenThrow(new IllegalStateException("테스트 DB 저장 실패"));
            }
            mvc.perform(multipart("/api/v1/projects").file(ProjectStorageTest.upload(ProjectStorageTest.zip("main.blend"))))
                    .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("PROJECT_STORAGE_ERROR"));
            assertEmpty();
        }
    }

    @Test
    void deniesArchiveAccessOutsideStorageWithoutExposingPaths() throws Exception {
        when(projects.findById(1L)).thenReturn(Optional.of(new Project("sample.zip", "../secret.zip", Instant.now())));
        mvc.perform(get("/api/v1/internal/projects/1/archive")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("프로젝트를 저장하거나 조회하지 못했습니다."));
    }

    @Test
    void validatesPositiveLimitsAndUsesLongMultipartSizesWithDiskBuffering() {
        var properties = new ProjectUploadProperties(DataSize.ofGigabytes(5), DataSize.ofGigabytes(25), 10000);
        var multipart = new ProjectUploadConfiguration().multipartConfigElement(properties);
        assertEquals(5L * 1024 * 1024 * 1024, multipart.getMaxFileSize());
        assertEquals(multipart.getMaxFileSize() + 1024 * 1024, multipart.getMaxRequestSize());
        assertEquals(0, multipart.getFileSizeThreshold());
        assertThrows(IllegalArgumentException.class,
                () -> new ProjectUploadProperties(DataSize.ofBytes(0), DataSize.ofBytes(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new ProjectUploadProperties(DataSize.ofBytes(1), DataSize.ofBytes(0), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new ProjectUploadProperties(DataSize.ofBytes(1), DataSize.ofBytes(1), 0));
    }
}
