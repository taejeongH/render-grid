package io.rendergrid.server.domain.metadata.dto;

import java.util.List;

public record SceneMetadataResponse(List<Scene> scenes, List<AssetDiagnostic> diagnostics,
        String blenderVersion, String analyzerVersion) {
    public SceneMetadataResponse(List<Scene> scenes, List<AssetDiagnostic> diagnostics) {
        this(scenes, diagnostics, null, null);
    }
    public record Scene(String name, int startFrame, int endFrame) {}
    public record AssetDiagnostic(String code, String path, String message) {}
}
