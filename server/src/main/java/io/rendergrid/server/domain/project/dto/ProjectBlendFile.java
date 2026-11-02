package io.rendergrid.server.domain.project.dto;

import java.nio.file.Path;

public record ProjectBlendFile(Path projectDirectory, Path blendFile) {}
