package io.rendergrid.server.project;

import java.time.Instant;
import java.util.List;

public record ProjectResponse(Long id, String name, List<String> blendFiles, Instant createdAt) {}
