package io.rendergrid.server.domain.metadata.controller;

import io.rendergrid.server.domain.metadata.dto.MetadataAnalysisResponse;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/projects")
public class MetadataController {
    private final MetadataAnalysisService metadataAnalysisService;
    public MetadataController(MetadataAnalysisService metadataAnalysisService) { this.metadataAnalysisService = metadataAnalysisService; }

    /** DB 접수를 완료한 뒤 응답한다. Blender 실행이나 실행 슬롯 확보를 기다리지 않는다. */
    @PostMapping("/{projectId}/analyses")
    public ResponseEntity<MetadataAnalysisResponse> request(@PathVariable long projectId, @RequestParam String blendFile,
            @RequestParam(defaultValue = "false") boolean refresh) throws IOException {
        return ResponseEntity.accepted().body(metadataAnalysisService.request(projectId, blendFile, refresh));
    }

    @GetMapping("/{projectId}/analyses")
    public MetadataAnalysisResponse status(@PathVariable long projectId, @RequestParam String blendFile) throws IOException {
        return metadataAnalysisService.status(projectId, blendFile);
    }

    /** 조회만으로 새 분석을 실행하지 않고 마지막 성공 결과를 반환한다. */
    @GetMapping("/{projectId}/scenes")
    public SceneMetadataResponse getScenes(@PathVariable long projectId, @RequestParam String blendFile) throws IOException {
        return metadataAnalysisService.getScenes(projectId, blendFile);
    }
}
