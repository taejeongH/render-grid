package io.rendergrid.server.domain.job;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.job.service.JobDeletionStorage;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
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

    @Test void cleanupUsesStoredOriginalPreviewAndLogsAndPreservesOtherAttempts() throws Exception {
        RenderGridProperties renderGridProperties = properties();
        OutputStorage outputStorage = new OutputStorage(renderGridProperties, new OutputValidator());
        JobDeletionStorage jobDeletionStorage = new JobDeletionStorage(renderGridProperties, outputStorage);
        Path staged = outputStorage.stage(new ByteArrayInputStream(new byte[]{1, 2}));
        outputStorage.install(7, staged);
        assertEquals("attempt-results/7/result", outputStorage.relativePath(7));
        assertEquals(outputStorage.file(7), outputStorage.confirmedFile("attempt-results/7/result"));
        Path preview = outputStorage.previewFile(7, 11);
        assertEquals(directory.resolve("outputs/attempt-results/7/previews/v1/11.png"), preview);
        Files.createDirectories(preview.getParent());
        Files.writeString(preview, "캐시");
        Path temporaryLog = outputStorage.createTemporaryLog(7);
        Files.writeString(outputStorage.logFile(7), "실행 로그");
        Path otherTemporaryLog = outputStorage.createTemporaryLog(70);
        Path otherLog = Files.writeString(outputStorage.logFile(70), "다른 실행");
        Path sharedStaging = outputStorage.stage(new ByteArrayInputStream(new byte[]{3}));

        List<String> paths = jobDeletionStorage.attemptCleanupPaths(7);
        assertEquals(List.of("attempt-results/7", "attempt-logs/7.log",
                "attempt-logs/" + temporaryLog.getFileName()), paths);
        for (String path : paths) jobDeletionStorage.delete("OUTPUT", path);
        for (String path : paths) jobDeletionStorage.delete("OUTPUT", path);

        assertFalse(Files.exists(outputStorage.file(7)));
        assertFalse(Files.exists(preview));
        assertFalse(Files.exists(outputStorage.logFile(7)));
        assertFalse(Files.exists(temporaryLog));
        assertTrue(Files.exists(otherTemporaryLog));
        assertTrue(Files.exists(otherLog));
        assertTrue(Files.exists(sharedStaging));
    }

    @Test void cleanupIncludesAttemptWithoutConfirmedOutputOrLogDirectory() throws Exception {
        assertEquals(List.of("attempt-results/9", "attempt-logs/9.log"), storage().attemptCleanupPaths(9));
    }

    @Test void cleanupEnumerationPropagatesPhysicalStorageFailure() throws Exception {
        Files.createDirectories(directory.resolve("outputs"));
        Files.writeString(directory.resolve("outputs/attempt-logs"), "디렉터리가 아닌 파일");
        assertThrows(IOException.class, () -> storage().attemptCleanupPaths(9));
    }

    @Test @EnabledOnOs(OS.LINUX) void refusesParentLinksAndDeletesTargetLinkWithoutFollowingIt() throws Exception {
        Path root = Files.createDirectory(directory.resolve("outputs"));
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Path outsideFile = Files.writeString(outside.resolve("result"), "보존할 파일");
        Path link = Files.createSymbolicLink(root.resolve("attempt-results"), outside);
        assertThrows(IOException.class, () -> storage().delete("OUTPUT", "attempt-results/result"));
        storage().delete("OUTPUT", "attempt-results");
        assertFalse(Files.exists(link));
        assertTrue(Files.exists(outsideFile));
    }

    private JobDeletionStorage storage() {
        RenderGridProperties renderGridProperties = properties();
        return new JobDeletionStorage(renderGridProperties, new OutputStorage(renderGridProperties, new OutputValidator()));
    }

    private RenderGridProperties properties() {
        return new RenderGridProperties(directory.resolve("projects"), directory.resolve("outputs"),
                directory.resolve("analysis"), "blender");
    }
}
