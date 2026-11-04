package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class OutputStorageReadTest {
    @TempDir Path directory;

    @Test void refusesPathsOutsideStorageAndMissingFiles() throws Exception {
        Path root = Files.createDirectory(directory.resolve("outputs"));
        Path outside = Files.writeString(directory.resolve("outside"), "비공개 파일");
        OutputStorage outputStorage = new OutputStorage(new RenderGridProperties(root, root, root, "blender"), new OutputValidator());
        assertThrows(IOException.class, () -> outputStorage.confirmedFile("../outside"));
        assertThrows(IOException.class, () -> outputStorage.confirmedFile(outside.toString()));
        assertThrows(IOException.class, () -> outputStorage.confirmedFile("missing"));
        assertThrows(IOException.class, () -> outputStorage.confirmedFile("."));
    }

    @Test @EnabledOnOs(OS.LINUX) void refusesOriginalAndPreviewPathsThroughSymbolicLinks() throws Exception {
        Path root = Files.createDirectory(directory.resolve("outputs"));
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Files.writeString(outside.resolve("result"), "비공개 파일");
        Files.createDirectories(root.resolve("attempt-results"));
        Files.createSymbolicLink(root.resolve("attempt-results/7"), outside);
        OutputStorage outputStorage = new OutputStorage(new RenderGridProperties(root, root, root, "blender"), new OutputValidator());
        assertThrows(IOException.class, () -> outputStorage.confirmedFile("attempt-results/7/result"));
        assertThrows(IOException.class, () -> outputStorage.previewFile(7, 11));
    }
}
