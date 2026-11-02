package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.domain.output.service.OutputPreviewService;
import io.rendergrid.server.common.config.RenderGridProperties;
import javax.imageio.ImageIO;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Tag("blender")
class BlenderOutputIntegrationTest {
    @TempDir Path directory;

    @Test void validatesActualBlenderPngAndExrCodecsWithoutChangingOriginalBytes() throws Exception {
        Path script = directory.resolve("fixture.py");
        try (var input = getClass().getResourceAsStream("/output/create_fixture.py")) { Files.copy(input, script); }
        Path log = directory.resolve("blender.log");
        Process process = new ProcessBuilder(System.getenv("BLENDER_EXECUTABLE"), "--background", "--factory-startup",
                "--disable-autoexec", "--python-exit-code", "20", "--python", script.toString(), "--", directory.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); }
                catch (Exception failure) { throw new IllegalStateException("테스트 로그를 읽을 수 없습니다.", failure); }
            });
        } finally { if (process.isAlive()) { process.destroyForcibly(); process.waitFor(); } }
        OutputValidator validator = new OutputValidator();
        OutputPreviewService outputPreviewService = new OutputPreviewService(new RenderGridProperties(
                directory, directory, directory.resolve("previews"), System.getenv("BLENDER_EXECUTABLE")));
        try (var files = Files.list(directory)) {
            var outputs = files.filter(file -> file.toString().endsWith(".png") || file.toString().endsWith(".exr")).toList();
            assertEquals(19, outputs.size());
            for (Path output : outputs) {
                byte[] original = Files.readAllBytes(output);
                assertEquals(output.toString().endsWith(".png") ? "PNG" : "EXR", validator.validate(output), output::toString);
                if (output.toString().endsWith(".exr")) {
                    try (var preview = outputPreviewService.create(output)) {
                        assertEquals("PNG", validator.validate(preview.file()));
                        var image = ImageIO.read(preview.file().toFile());
                        assertEquals(16, image.getWidth());
                        assertEquals(300, image.getHeight());
                        boolean visibleRgb = false;
                        for (int y = 0; y < image.getHeight(); y++) {
                            for (int x = 0; x < image.getWidth(); x++) {
                                visibleRgb |= (image.getRGB(x, y) & 0x00ffffff) != 0;
                            }
                        }
                        // 값이 없는 UserAOV 대신 실제 Combined 색상이 미리보기에 포함되어야 한다.
                        assertTrue(visibleRgb, output::toString);
                    }
                    try (var previews = Files.list(directory.resolve("previews"))) { assertEquals(0, previews.count()); }
                }
                assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(original),
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output)));
                Path truncated = directory.resolve("truncated");
                Files.write(truncated, Arrays.copyOf(original, original.length - 1));
                assertThrows(BusinessException.class, () -> validator.validate(truncated), output::toString);
            }
        }
    }
}
