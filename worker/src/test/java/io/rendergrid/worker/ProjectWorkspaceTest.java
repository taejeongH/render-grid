package io.rendergrid.worker;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.zip.CRC32;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProjectWorkspaceTest {
    @TempDir Path directory;

    Path archive(String... names) throws Exception {
        Path archive = Files.createTempFile(directory, "project", ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(new byte[]{1, 2, 3});
                zip.closeEntry();
            }
        }
        return archive;
    }

    @Test void rejectsEscapePlatformPathsAndCollisions() throws Exception {
        for (String name : new String[]{"../outside.blend", "/scene.blend", "C:/scene.blend", "a\\scene.blend", "NUL.blend", "scene.blend "}) {
            assertThrows(IOException.class, () -> ProjectWorkspace.extract(archive(name), directory.resolve("files-" + System.nanoTime()), name));
        }
        for (String[] names : new String[][]{{"Scene.blend", "scene.blend"}, {"folder", "folder/scene.blend"}, {"A/x.blend", "a/y.blend"}}) {
            assertThrows(IOException.class, () -> ProjectWorkspace.extract(archive(names), directory.resolve("files-" + System.nanoTime()), "scene.blend"));
        }
        assertFalse(Files.exists(directory.getParent().resolve("outside.blend")));
    }

    @Test void isolatesCopiesAndRejectsMissingBlendAndBoundedStreams() throws Exception {
        Path archive = archive("한글 공백/scene.blend", "textures/image.png");
        Path first = ProjectWorkspace.extract(archive, directory.resolve("first"), "한글 공백/scene.blend");
        Path second = ProjectWorkspace.extract(archive, directory.resolve("second"), "한글 공백/scene.blend");
        Files.writeString(first, "수정");
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(second));
        assertThrows(IOException.class, () -> ProjectWorkspace.extract(archive, directory.resolve("missing"), "absent.blend"));
        assertThrows(IOException.class, () -> ProjectWorkspace.copy(new ByteArrayInputStream(new byte[5]), new ByteArrayOutputStream(), 4, null));
        assertTrue(Files.isRegularFile(ProjectWorkspace.extract(archive("SCENE.BLEND"), directory.resolve("uppercase"), "SCENE.BLEND")));
    }

    @Test void rejectsSymbolicLinksAndCorruptedEntryCrc() throws Exception {
        Path linkArchive = directory.resolve("links.zip");
        try (var zip = new ZipArchiveOutputStream(linkArchive.toFile())) {
            var entry = new ZipArchiveEntry("scene.blend");
            entry.setUnixMode(UnixStat.LINK_FLAG | 0777);
            zip.putArchiveEntry(entry);
            zip.write("../outside".getBytes());
            zip.closeArchiveEntry();
        }
        assertThrows(IOException.class, () -> ProjectWorkspace.extract(linkArchive, directory.resolve("links"), "scene.blend"));
        Path corrupted = directory.resolve("crc.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(corrupted))) {
            ZipEntry entry = new ZipEntry("scene.blend");
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(3);
            var crc = new CRC32();
            crc.update(new byte[]{1, 2, 3});
            entry.setCrc(crc.getValue());
            zip.putNextEntry(entry);
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
        }
        byte[] bytes = Files.readAllBytes(corrupted);
        bytes[30 + "scene.blend".length()] = 4;
        Files.write(corrupted, bytes);
        assertThrows(IOException.class, () -> ProjectWorkspace.extract(corrupted, directory.resolve("crc"), "scene.blend"));
    }
}
