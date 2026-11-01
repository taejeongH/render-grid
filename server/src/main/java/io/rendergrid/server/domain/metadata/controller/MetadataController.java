package io.rendergrid.server.domain.metadata.controller;

import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.project.service.ProjectService;
import java.io.IOException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/projects")
public class MetadataController {
    private final ProjectService projects;
    private final BlenderMetadataAnalyzer analyzer;

    public MetadataController(ProjectService projects, BlenderMetadataAnalyzer analyzer) {
        this.projects = projects;
        this.analyzer = analyzer;
    }

    @GetMapping("/{projectId}/scenes")
    public SceneMetadataResponse getScenes(@PathVariable long projectId, @RequestParam String blendFile)
            throws IOException {
        return analyzer.analyze(projects.getProjectBlendFile(projectId, blendFile));
    }
}
