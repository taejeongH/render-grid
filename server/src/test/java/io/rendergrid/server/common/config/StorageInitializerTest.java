package io.rendergrid.server.common.config;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

class StorageInitializerTest {
    @TempDir Path directory;

    @Test
    void preparesConfiguredDirectoriesAndReportsUnusablePath() throws Exception {
        var props = new RenderGridProperties(directory.resolve("projects"), directory.resolve("outputs"),
                directory.resolve("analysis"), "blender");
        var initializer = new StorageInitializer(props);
        initializer.run(new DefaultApplicationArguments());
        assertTrue(Files.isDirectory(props.projectsDirectory()));
        assertTrue(Files.isDirectory(props.outputsDirectory()));
        assertTrue(Files.isDirectory(props.analysisDirectory()));
        Path file = Files.writeString(directory.resolve("file"), "not a directory");
        var invalid = new StorageInitializer(new RenderGridProperties(file, props.outputsDirectory(),
                props.analysisDirectory(), "blender"));
        assertThrows(java.io.IOException.class, () -> invalid.run(new DefaultApplicationArguments()));
    }

    @Test
    void rejectsMissingStorageAndBlankExecutable() {
        assertThrows(IllegalArgumentException.class,
                () -> new RenderGridProperties(null, directory, directory, "blender"));
        assertThrows(IllegalArgumentException.class,
                () -> new RenderGridProperties(directory, directory, directory, " "));
    }
}
