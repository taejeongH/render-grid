package io.rendergrid.server.domain.project.dto;

import java.nio.file.Path;

public record ProjectArchiveFile(Path archivePath, String fileName) {}
