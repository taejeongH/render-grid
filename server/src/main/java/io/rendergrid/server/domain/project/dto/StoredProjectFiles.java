package io.rendergrid.server.domain.project.dto;

import java.util.List;

public record StoredProjectFiles(String archivePath, List<String> blendFiles) {}
