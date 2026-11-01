package io.rendergrid.server;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("rendergrid")
public record RenderGridProperties(Path projectsDirectory, Path outputsDirectory,
                                   Path analysisDirectory, String blenderExecutable) {
    public RenderGridProperties {
        if (projectsDirectory == null || outputsDirectory == null || analysisDirectory == null) {
            throw new IllegalArgumentException("All RenderGrid storage directories must be configured");
        }
        if (blenderExecutable == null || blenderExecutable.isBlank()) {
            throw new IllegalArgumentException("BLENDER_EXECUTABLE must not be blank");
        }
    }
}
