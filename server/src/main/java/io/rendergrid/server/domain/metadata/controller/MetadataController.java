package io.rendergrid.server.domain.metadata.controller;

import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import java.io.IOException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/projects")
public class MetadataController {
    private final BlenderMetadataAnalyzer blenderMetadataAnalyzer;

    public MetadataController(BlenderMetadataAnalyzer blenderMetadataAnalyzer) {
        this.blenderMetadataAnalyzer = blenderMetadataAnalyzer;
    }

    @GetMapping("/{projectId}/scenes")
    public SceneMetadataResponse getScenes(@PathVariable long projectId, @RequestParam String blendFile)
            throws IOException {
        return blenderMetadataAnalyzer.analyze(projectId, blendFile);
    }
}
