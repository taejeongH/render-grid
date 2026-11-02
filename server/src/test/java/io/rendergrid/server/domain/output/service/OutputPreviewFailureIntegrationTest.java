package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("blender")
class OutputPreviewFailureIntegrationTest {
    @TempDir Path directory;

    @Test void conversionFailureAndTimeoutPreserveOriginalAndCleanWorkspace() throws Exception {
        Path original = directory.resolve("original.exr");
        byte[] bytes = new byte[]{1, 2, 3, 4};
        Files.write(original, bytes);
        RenderGridProperties renderGridProperties = new RenderGridProperties(directory, directory,
                directory.resolve("analysis"), System.getenv("BLENDER_EXECUTABLE"));
        OutputPreviewService service = new OutputPreviewService(renderGridProperties);
        BusinessException failure = assertThrows(BusinessException.class, () -> service.create(original));
        assertEquals("OUTPUT_PREVIEW_UNAVAILABLE", failure.getErrorCode().getCode());
        assertNotNull(failure.getCause());
        assertArrayEquals(bytes, Files.readAllBytes(original));
        OutputPreviewService shortTimeout = new OutputPreviewService(renderGridProperties) {
            @Override Duration timeout() { return Duration.ofMillis(1); }
        };
        assertEquals("OUTPUT_PREVIEW_UNAVAILABLE", assertThrows(BusinessException.class,
                () -> shortTimeout.create(original)).getErrorCode().getCode());
        assertArrayEquals(bytes, Files.readAllBytes(original));
        try (var files = Files.list(directory.resolve("analysis"))) { assertEquals(0, files.count()); }
    }
}
