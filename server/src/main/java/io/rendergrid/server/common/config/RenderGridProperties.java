package io.rendergrid.server.common.config;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("rendergrid")
public record RenderGridProperties(Path projectsDirectory, Path outputsDirectory,
                                   Path analysisDirectory, String blenderExecutable) {
    public RenderGridProperties {
        if (projectsDirectory == null || outputsDirectory == null || analysisDirectory == null) {
            throw new IllegalArgumentException("RenderGrid의 모든 저장 디렉터리를 설정해야 합니다.");
        }
        if (blenderExecutable == null || blenderExecutable.isBlank()) {
            throw new IllegalArgumentException("BLENDER_EXECUTABLE은 비어 있을 수 없습니다.");
        }
    }
}
