package io.rendergrid.server.domain.project;

import io.rendergrid.server.common.config.ProjectUploadProperties;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.project.service.ProjectStorage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.apache.commons.compress.archivers.zip.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.unit.DataSize;

import static org.junit.jupiter.api.Assertions.*;

class ProjectStorageTest {
    @TempDir Path root;

    ProjectStorage storage(long archive, long expanded, int entries) {
        return new ProjectStorage(new RenderGridProperties(root.resolve("projects"), root.resolve("outputs"),
                root.resolve("analysis"), "blender"), new ProjectUploadProperties(DataSize.ofBytes(archive),
                DataSize.ofBytes(expanded), entries));
    }

    static MockMultipartFile upload(byte[] data) {
        return new MockMultipartFile("file", "sample.zip", "application/zip", data);
    }

    static byte[] zip(String... names) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(bytes)) {
            for (String name : names) {
                zip.putArchiveEntry(new ZipArchiveEntry(name));
                if (!name.endsWith("/")) zip.write(("data:" + name).getBytes(StandardCharsets.UTF_8));
                zip.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    void assertEmpty() throws IOException {
        Path projects = root.resolve("projects");
        if (Files.exists(projects)) {
            try (var children = Files.list(projects)) { assertEquals(0, children.count()); }
        }
    }

    @Test
    void retainsOriginalArchiveAndRelativeAssetsAcrossStorageRestart() throws Exception {
        byte[] original = zip("scene/", "scene/main.blend", "test.blend", "textures/color.png");
        var storage = storage(10000, 10000, 10);
        var result = storage.storeProject(upload(original));
        assertEquals(List.of("scene/main.blend", "test.blend"), result.blendFiles());
        Path archive = storage.getProjectArchivePath(result.archivePath());
        assertArrayEquals(original, Files.readAllBytes(archive));
        assertEquals("data:textures/color.png", Files.readString(archive.getParent().resolve("files/textures/color.png")));
        var restarted = storage(10000, 10000, 10);
        assertEquals(result.blendFiles(), restarted.getBlendFilePaths(result.archivePath()));
        assertArrayEquals(original, Files.readAllBytes(restarted.getProjectArchivePath(result.archivePath())));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../escape.blend", "a/../../escape.blend", "/absolute.blend", "C:/escape.blend",
            "//server/share/file.blend", "a/../escape.blend", "a/./file.blend", "a//file.blend", "a/file.blend:ads",
            "a/NUL.blend", "a/CON.blend", "a/trailing./file.blend", "a/trailing /file.blend"})
    void rejectsUnsafePathsAndCleansAllFiles(String name) throws Exception {
        var failure = assertThrows(BusinessException.class,
                () -> storage(10000, 10000, 10).storeProject(upload(zip("valid.blend", name))));
        assertEquals(422, failure.getErrorCode().getStatus().value());
        assertEquals(ProjectErrorCode.PROJECT_INVALID_ARCHIVE_PATH, failure.getErrorCode());
        assertEmpty();
        assertFalse(Files.exists(root.resolve("escape.blend")));
    }

    @Test
    void rejectsDuplicateCaseCollisionsAndFileDirectoryConflicts() throws Exception {
        for (String[] names : List.of(new String[]{"a.blend", "a.blend"},
                new String[]{"A.blend", "a.blend"}, new String[]{"a", "a/main.blend"},
                new String[]{"a/main.blend", "a"}, new String[]{"A/one.blend", "a/two.blend"})) {
            var failure = assertThrows(BusinessException.class, () -> storage(10000, 10000, 10).storeProject(upload(zip(names))));
            assertEquals(ProjectErrorCode.PROJECT_ARCHIVE_PATH_CONFLICT, failure.getErrorCode());
            assertEmpty();
        }
    }

    @Test
    void rejectsLinksAndSpecialFiles() throws Exception {
        for (int mode : new int[]{UnixStat.LINK_FLAG | 0777, 0010000 | 0644}) {
            var bytes = new ByteArrayOutputStream();
            try (var zip = new ZipArchiveOutputStream(bytes)) {
                var link = new ZipArchiveEntry("escape.blend");
                link.setUnixMode(mode);
                zip.putArchiveEntry(link);
                zip.write("../../outside".getBytes(StandardCharsets.UTF_8));
                zip.closeArchiveEntry();
            }
            var failure = assertThrows(BusinessException.class, () -> storage(10000, 10000, 10).storeProject(upload(bytes.toByteArray())));
            assertEquals(ProjectErrorCode.PROJECT_UNSUPPORTED_ARCHIVE_ENTRY, failure.getErrorCode());
            assertEmpty();
        }
    }

    @Test
    void rejectsInvalidTruncatedEmptyAndBlendlessArchives() throws Exception {
        byte[] valid = zip("main.blend");
        for (byte[] bytes : List.of(new byte[0], "not zip".getBytes(StandardCharsets.UTF_8),
                Arrays.copyOf(valid, valid.length / 2))) {
            var failure = assertThrows(BusinessException.class, () -> storage(10000, 10000, 10).storeProject(upload(bytes)));
            assertEquals(ProjectErrorCode.PROJECT_INVALID_ARCHIVE, failure.getErrorCode());
            assertEmpty();
        }
        for (byte[] bytes : List.of(zip(), zip("textures/color.png"))) {
            var failure = assertThrows(BusinessException.class, () -> storage(10000, 10000, 10).storeProject(upload(bytes)));
            assertEquals(ProjectErrorCode.PROJECT_BLEND_FILE_NOT_FOUND, failure.getErrorCode());
            assertEmpty();
        }
    }

    @Test
    void rejectsCrcMismatchAndForgedExpandedSize() throws Exception {
        byte[] valid = zip("main.blend");
        int central = signature(valid, new byte[]{0x50, 0x4b, 0x01, 0x02});
        byte[] wrongCrc = valid.clone();
        wrongCrc[central + 16] ^= 0x01;
        var crcFailure = assertThrows(BusinessException.class, () -> storage(10000, 10000, 10).storeProject(upload(wrongCrc)));
        assertEquals(ProjectErrorCode.PROJECT_INVALID_ARCHIVE, crcFailure.getErrorCode());
        assertEmpty();
        byte[] wrongSize = valid.clone();
        Arrays.fill(wrongSize, central + 24, central + 28, (byte) 0);
        var sizeFailure = assertThrows(BusinessException.class, () -> storage(10000, 10000, 10).storeProject(upload(wrongSize)));
        assertEquals(ProjectErrorCode.PROJECT_INVALID_ARCHIVE, sizeFailure.getErrorCode());
        assertEmpty();
        var failure = assertThrows(BusinessException.class, () -> storage(10000, 5, 10).storeProject(upload(wrongSize)));
        assertEquals(413, failure.getErrorCode().getStatus().value());
        assertEquals(ProjectErrorCode.PROJECT_LIMIT_EXCEEDED, failure.getErrorCode());
        assertEmpty();
    }

    private static int signature(byte[] data, byte[] signature) {
        for (int i = 0; i <= data.length - signature.length; i++) {
            if (Arrays.equals(data, i, i + signature.length, signature, 0, signature.length)) return i;
        }
        throw new IllegalArgumentException("테스트 ZIP에 중앙 디렉터리가 없습니다.");
    }

    @Test
    void enforcesArchiveExpandedAndEntryLimitsIncludingExactBoundaries() throws Exception {
        byte[] bytes = zip("a.blend", "b.blend");
        for (ProjectStorage storage : List.of(storage(bytes.length - 1, 10000, 10),
                storage(10000, 23, 10), storage(10000, 10000, 1))) {
            var failure = assertThrows(BusinessException.class, () -> storage.storeProject(upload(bytes)));
            assertEquals(413, failure.getErrorCode().getStatus().value());
            assertEquals(ProjectErrorCode.PROJECT_LIMIT_EXCEEDED, failure.getErrorCode());
            assertEmpty();
        }
        var exact = storage(bytes.length, 24, 2).storeProject(upload(bytes));
        assertEquals(2, exact.blendFiles().size());
    }

    @Test
    void countsArchiveBytesEvenWhenReportedLengthIsWrong() throws Exception {
        byte[] bytes = zip("a.blend");
        var inaccurate = new MockMultipartFile("file", "sample.zip", "application/zip", bytes) {
            @Override public long getSize() { return 1; }
        };
        assertEquals(413, assertThrows(BusinessException.class,
                () -> storage(bytes.length - 1, 10000, 10).storeProject(inaccurate)).getErrorCode().getStatus().value());
        assertEmpty();
    }

    @Test
    void cleansPartialCopyOnTransferFailureWithoutHidingCause() throws Exception {
        var interrupted = new MockMultipartFile("file", "sample.zip", "application/zip", new byte[]{1}) {
            @Override public InputStream getInputStream() {
                return new InputStream() {
                    int reads;
                    @Override public int read() throws IOException {
                        if (++reads > 4) throw new IOException("테스트 전송 중단");
                        return 1;
                    }
                    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                        bytes[offset] = (byte) read();
                        return 1;
                    }
                };
            }
        };
        var failure = assertThrows(IOException.class, () -> storage(10000, 10000, 10).storeProject(interrupted));
        assertEquals("테스트 전송 중단", failure.getMessage());
        assertEmpty();
    }

    @Test
    void isolatesConcurrentUploadsWithTheSameName() throws Exception {
        var storage = storage(10000, 10000, 10);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> storage.storeProject(upload(zip("main.blend"))));
            var second = executor.submit(() -> storage.storeProject(upload(zip("main.blend"))));
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertNotEquals(a.archivePath(), b.archivePath());
            assertTrue(Files.exists(storage.getProjectArchivePath(a.archivePath())));
            assertTrue(Files.exists(storage.getProjectArchivePath(b.archivePath())));
        }
    }

    @Test
    void rejectsStoredPathsOutsideRoot() {
        var storage = storage(10000, 10000, 10);
        assertThrows(IOException.class, () -> storage.getProjectArchivePath("../outside.zip"));
        assertThrows(IOException.class, () -> storage.getProjectArchivePath(root.resolve("outside.zip").toString()));
    }

    @Test
    void supportsZip64ArchivesWithoutLargeTestFixtures() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipArchiveOutputStream(bytes)) {
            zip.setUseZip64(Zip64Mode.Always);
            zip.putArchiveEntry(new ZipArchiveEntry("main.blend"));
            zip.write(new byte[]{1});
            zip.closeArchiveEntry();
        }
        assertEquals(List.of("main.blend"), storage(10000, 10000, 10).storeProject(upload(bytes.toByteArray())).blendFiles());
    }

    @Test
    void preservesMalformedZipCauseAndStorageFailuresAsDifferentTypes() throws Exception {
        var invalid = assertThrows(BusinessException.class,
                () -> storage(10000, 10000, 10).storeProject(upload(new byte[]{1, 2, 3})));
        assertInstanceOf(IOException.class, invalid.getCause());
        assertEquals(ProjectErrorCode.PROJECT_INVALID_ARCHIVE, invalid.getErrorCode());
        assertEmpty();
        Files.createFile(root.resolve("projects/blocking-file"));
        var brokenStorage = new ProjectStorage(new RenderGridProperties(root.resolve("projects/blocking-file"), root, root,
                "blender"), new ProjectUploadProperties(DataSize.ofBytes(10000), DataSize.ofBytes(10000), 10));
        assertThrows(FileAlreadyExistsException.class, () -> brokenStorage.storeProject(upload(zip("main.blend"))));
    }
}
