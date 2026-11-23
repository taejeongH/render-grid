package io.rendergrid.server.domain.metadata;

import io.rendergrid.server.common.config.MetadataProperties;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.project.dto.ProjectBlendFile;
import org.springframework.core.io.DefaultResourceLoader;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BlenderMetadataAnalyzerTest {
    @TempDir Path directory;

    private BlenderMetadataAnalyzer blenderMetadataAnalyzer() throws IOException {
        return new BlenderMetadataAnalyzer(new RenderGridProperties(directory, directory, directory, "blender"),
                new MetadataProperties(Duration.ofSeconds(60), "classpath:/metadata/analyze.py"), new DefaultResourceLoader());
    }

    private MockedConstruction<ProcessBuilder> process(String result, int exit, boolean finishes) throws Exception {
        Process process = mock(Process.class);
        when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(finishes);
        when(process.exitValue()).thenReturn(exit);
        return mockConstruction(ProcessBuilder.class, (builder, context) -> {
            when(builder.directory(any())).thenReturn(builder);
            when(builder.redirectErrorStream(true)).thenReturn(builder);
            when(builder.redirectOutput(any(java.io.File.class))).thenAnswer(invocation -> {
                Files.writeString(((java.io.File) invocation.getArgument(0)).toPath(), "테스트 Blender 원본 오류");
                return builder;
            });
            when(builder.start()).thenAnswer(invocation -> {
                String[] command = (String[]) context.arguments().getFirst();
                assertTrue(java.util.List.of(command).contains("--disable-autoexec"));
                assertTrue(java.util.List.of(command).contains("--factory-startup"));
                if (result != null) Files.writeString(Path.of(command[command.length - 1]), result);
                return process;
            });
        });
    }

    @Test
    void readsStructuredResultAndCleansWorkspace() throws Exception {
        try (var construction = process("""
                {"status":"SUCCESS","scenes":[{"name":"한글 Scene","startFrame":-5,"endFrame":120}],
                 "diagnostics":[{"code":"ASSET_MISSING","path":"//missing.png","message":"누락"}]}
                """, 0, true)) {
            var result = blenderMetadataAnalyzer().analyze(new ProjectBlendFile(directory, directory.resolve("main.blend")), MetadataUseFixture.create().open(1));
            assertEquals("한글 Scene", result.scenes().getFirst().name());
            assertEquals(-5, result.scenes().getFirst().startFrame());
            assertEquals("ASSET_MISSING", result.diagnostics().getFirst().code());
        }
        assertEmpty();
    }

    @Test
    void distinguishesInvalidBlendAndPreservesBlenderOutput() throws Exception {
        try (var construction = process("{\"status\":\"INVALID_BLEND\"}", 0, true)) {
            BusinessException failure = assertThrows(BusinessException.class,
                    () -> blenderMetadataAnalyzer().analyze(new ProjectBlendFile(directory, directory.resolve("main.blend")), MetadataUseFixture.create().open(1)));
            assertEquals("METADATA_INVALID_BLEND", failure.getErrorCode().getCode());
            assertTrue(failure.getCause().getMessage().contains("테스트 Blender 원본 오류"));
        }
        assertEmpty();
    }

    @Test
    void processFailureAndBrokenProtocolRemainInfrastructureFailures() throws Exception {
        for (String result : new String[]{null, "{}", "invalid-json"}) {
            try (var construction = process(result, 0, true)) {
                Exception failure = assertThrows(Exception.class,
                        () -> blenderMetadataAnalyzer().analyze(new ProjectBlendFile(directory, directory.resolve("main.blend")), MetadataUseFixture.create().open(1)));
                assertFalse(failure instanceof BusinessException);
            }
            assertEmpty();
        }
        try (var construction = process(null, 1, true)) {
            IOException failure = assertThrows(IOException.class,
                    () -> blenderMetadataAnalyzer().analyze(new ProjectBlendFile(directory, directory.resolve("main.blend")), MetadataUseFixture.create().open(1)));
            assertTrue(failure.getMessage().contains("테스트 Blender 원본 오류"));
        }
        assertEmpty();
    }

    @Test
    void timesOutStopsProcessAndCleansWorkspace() throws Exception {
        try (var construction = process(null, 0, false)) {
            BusinessException failure = assertThrows(BusinessException.class,
                    () -> blenderMetadataAnalyzer().analyze(new ProjectBlendFile(directory, directory.resolve("main.blend")), MetadataUseFixture.create().open(1)));
            assertEquals("METADATA_ANALYSIS_TIMEOUT", failure.getErrorCode().getCode());
            Process process = construction.constructed().getFirst().start();
            verify(process).destroyForcibly();
        }
        assertEmpty();
    }

    @Test
    void rejectsInvalidTimeoutSettings() {
        for (Duration duration : new Duration[]{null, Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(1),
                Duration.ofSeconds(Long.MAX_VALUE)}) {
            assertThrows(IllegalArgumentException.class, () -> new MetadataProperties(duration, "classpath:/metadata/analyze.py"));
        }
    }

    @Test
    void missingExecutableRemainsIoFailureAndCleansWorkspace() throws Exception {
        var blenderMetadataAnalyzer = new BlenderMetadataAnalyzer(new RenderGridProperties(directory, directory, directory,
                directory.resolve("missing-blender").toString()), new MetadataProperties(Duration.ofSeconds(60), "classpath:/metadata/analyze.py"), new DefaultResourceLoader());
        assertThrows(IOException.class, () -> blenderMetadataAnalyzer.analyze(new ProjectBlendFile(directory, directory.resolve("main.blend")), MetadataUseFixture.create().open(1)));
        assertEmpty();
    }

    @Test
    void interruptedWaitStopsProcessAndPreservesInterrupt() throws Exception {
        Process process = mock(Process.class);
        when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenThrow(new InterruptedException("테스트 대기 중단"));
        when(process.isAlive()).thenReturn(true, false);
        try (var construction = mockConstruction(ProcessBuilder.class, (builder, context) -> {
            when(builder.directory(any())).thenReturn(builder);
            when(builder.redirectErrorStream(true)).thenReturn(builder);
            when(builder.redirectOutput(any(java.io.File.class))).thenReturn(builder);
            when(builder.start()).thenReturn(process);
        })) {
            try {
                IOException failure = assertThrows(IOException.class,
                        () -> blenderMetadataAnalyzer().analyze(new ProjectBlendFile(directory, directory.resolve("main.blend")), MetadataUseFixture.create().open(1)));
                assertInstanceOf(InterruptedException.class, failure.getCause());
                assertTrue(Thread.currentThread().isInterrupted());
                verify(process).destroyForcibly();
            } finally { Thread.interrupted(); }
        }
        assertEmpty();
    }

    @Test
    void missingConfiguredScriptFailsBeforeProcessStartAndCleansWorkspace() throws Exception {
        var blenderMetadataAnalyzer = new BlenderMetadataAnalyzer(
                new RenderGridProperties(directory, directory, directory, "blender"),
                new MetadataProperties(Duration.ofSeconds(60), "classpath:/metadata/missing-script.py"),
                new DefaultResourceLoader());
        try (var construction = mockConstruction(ProcessBuilder.class)) {
            assertThrows(IOException.class, () -> blenderMetadataAnalyzer.analyze(new ProjectBlendFile(directory, directory.resolve("main.blend")), MetadataUseFixture.create().open(1)));
            assertTrue(construction.constructed().isEmpty());
        }
        assertEmpty();
    }

    private void assertEmpty() throws IOException {
        try (var children = Files.list(directory)) { assertEquals(0, children.count()); }
    }
}
