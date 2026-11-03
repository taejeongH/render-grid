package io.rendergrid.server.domain.job;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.job.service.JobDeletionStorage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class JobDeletionStorageTest {
    @TempDir Path directory;
    @Test void deletesOnlyTargetTreeAndAcceptsMissingFiles() throws Exception {
        Path projects = Files.createDirectory(directory.resolve("projects"));
        Path target = Files.createDirectories(projects.resolve("one/files"));
        Files.writeString(target.resolve("scene.blend"), "fixture");
        Path other = Files.writeString(projects.resolve("other.zip"), "fixture");
        JobDeletionStorage storage = storage();
        storage.delete("PROJECT", "one");
        storage.delete("PROJECT", "one");
        assertFalse(Files.exists(target));
        assertTrue(Files.exists(other));
    }
    @Test void rejectsRootAbsoluteAndEscapingPaths() {
        JobDeletionStorage storage = storage();
        for (String path : new String[]{"", ".", "../outside", directory.resolve("outside").toString()}) {
            assertThrows(IOException.class, () -> storage.delete("PROJECT", path), path);
        }
        assertThrows(IOException.class, () -> storage.delete("UNKNOWN", "one"));
    }
    private JobDeletionStorage storage() {
        return new JobDeletionStorage(new RenderGridProperties(directory.resolve("projects"), directory.resolve("outputs"),
                directory.resolve("analysis"), "blender"));
    }
}
