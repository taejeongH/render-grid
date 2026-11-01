package io.rendergrid.server.domain.project.controller;

import io.rendergrid.server.domain.project.dto.ProjectResponse;
import io.rendergrid.server.domain.project.service.ProjectService;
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
    private final ProjectService service;

    public ProjectController(ProjectService service) { this.service = service; }

    @PostMapping(value = "/projects", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ProjectResponse> upload(@RequestPart("file") MultipartFile file) throws IOException {
        ProjectResponse response = service.upload(file);
        return ResponseEntity.created(URI.create("/api/v1/projects/" + response.id())).body(response);
    }

    @GetMapping("/projects")
    public List<ProjectResponse> list() throws IOException { return service.list(); }

    @GetMapping("/projects/{projectId}")
    public ProjectResponse detail(@PathVariable long projectId) throws IOException { return service.detail(projectId); }

    @GetMapping("/internal/projects/{projectId}/archive")
    public ResponseEntity<Resource> archive(@PathVariable long projectId) throws IOException {
        var archive = service.archive(projectId);
        Resource resource = new FileSystemResource(archive.path());
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .contentLength(resource.contentLength())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(archive.name(), StandardCharsets.UTF_8).build().toString())
                .body(resource);
    }
}
