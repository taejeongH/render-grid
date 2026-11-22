package io.rendergrid.server.domain.project.controller;

import io.rendergrid.server.common.web.FileDownloadResponse;
import io.rendergrid.server.domain.project.dto.ProjectArchiveFile;
import io.rendergrid.server.domain.project.dto.ProjectResponse;
import io.rendergrid.server.domain.project.service.ProjectService;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1")
public class ProjectController {
    private final ProjectService projectService;

    private final ProjectDeletionService projectDeletionService;
    public ProjectController(ProjectService projectService, ProjectDeletionService projectDeletionService) {
        this.projectService = projectService;
        this.projectDeletionService = projectDeletionService;
    }

    @DeleteMapping("/projects/{projectId}")
    public ResponseEntity<Void> delete(@PathVariable long projectId) {
        if (projectId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        return projectDeletionService.request(projectId) ? ResponseEntity.accepted().build() : ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/projects", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ProjectResponse> uploadProject(@RequestPart("file") MultipartFile multipartFile) throws IOException {
        ProjectResponse projectResponse = projectService.uploadProject(multipartFile);
        return ResponseEntity.created(URI.create("/api/v1/projects/" + projectResponse.id())).body(projectResponse);
    }

    @GetMapping("/projects")
    public List<ProjectResponse> getProjectList() throws IOException {
        return projectService.getProjectList();
    }

    @GetMapping("/projects/{projectId}")
    public ProjectResponse getProjectDetail(@PathVariable long projectId) throws IOException {
        return projectService.getProjectDetail(projectId);
    }

    @GetMapping("/internal/projects/{projectId}/archive")
    public ResponseEntity<Resource> downloadProjectArchive(@PathVariable long projectId) throws IOException {
        ProjectArchiveFile projectArchiveFile = projectService.getProjectArchive(projectId);
        Resource archiveResource = new FileSystemResource(projectArchiveFile.archivePath());
        return FileDownloadResponse.attachment(archiveResource, MediaType.parseMediaType("application/zip"),
                projectArchiveFile.fileName(), StandardCharsets.UTF_8);
    }
}
