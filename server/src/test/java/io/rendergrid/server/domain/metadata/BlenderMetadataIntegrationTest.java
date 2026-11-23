package io.rendergrid.server.domain.metadata;

import io.rendergrid.server.common.config.*;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.metadata.controller.MetadataController;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.project.dto.ProjectBlendFile;
import io.rendergrid.server.domain.project.service.ProjectService;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.core.io.DefaultResourceLoader;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Tag("blender")
class BlenderMetadataIntegrationTest {
    @TempDir static Path directory;
    static Path project;
    static String blender;

    @BeforeAll
    static void createFixture() throws Exception {
        blender = System.getenv("BLENDER_EXECUTABLE");
        assertNotNull(blender, "BLENDER_EXECUTABLE을 설정해야 합니다.");
        project = Files.createDirectory(directory.resolve("프로젝트 공백"));
        Path script = directory.resolve("fixture.py");
        try (var source = BlenderMetadataIntegrationTest.class.getResourceAsStream("/metadata/create_fixture.py")) {
            assertNotNull(source);
            Files.copy(source, script);
        }
        Path log = directory.resolve("fixture.log");
        Process process = new ProcessBuilder(blender, "--background", "--factory-startup", "--disable-autoexec",
                "--python-exit-code", "1", "--python", script.toString(), "--", project.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Blender 테스트 샘플 생성 제한 시간을 초과했습니다.");
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); }
                catch (Exception failure) { throw new RuntimeException("테스트 로그를 읽을 수 없습니다.", failure); }
            });
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(); }
        }
    }

    private BlenderMetadataAnalyzer blenderMetadataAnalyzer(Duration timeout) throws Exception {
        return blenderMetadataAnalyzer(timeout, "classpath:/metadata/analyze.py");
    }

    private BlenderMetadataAnalyzer blenderMetadataAnalyzer(Duration timeout, String scriptLocation) throws Exception {
        ProjectService projectService = mock(ProjectService.class);
        when(projectService.getProjectBlendFile(eq(1L), anyString()))
                .thenAnswer(invocation -> input(invocation.getArgument(1)));
        return new BlenderMetadataAnalyzer(new RenderGridProperties(project, project,
                directory.resolve("analysis"), blender), new MetadataProperties(timeout, scriptLocation),
                projectService, new DefaultResourceLoader(), MetadataUseFixture.create());
    }

    private ProjectBlendFile input(String name) {
        return new ProjectBlendFile(project.resolve("files"), project.resolve("files").resolve(name));
    }

    @Test
    void returnsRealScenesRangesAndAssetDiagnosticsOverHttpWithoutChangingBlend() throws Exception {
        var input = input("장면 폴더/main.blend");
        byte[] before = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(input.blendFile()));
        var blenderMetadataAnalyzer = blenderMetadataAnalyzer(Duration.ofSeconds(60));
        var mvc = MockMvcBuilders.standaloneSetup(new MetadataController(blenderMetadataAnalyzer))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/projects/1/scenes").param("blendFile", "장면 폴더/main.blend"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.scenes.length()").value(3))
                .andExpect(jsonPath("$.scenes[?(@.name == '제품 Scene')].endFrame").value(120))
                .andExpect(jsonPath("$.scenes[?(@.name == '미리보기 Scene')].startFrame").value(5))
                .andExpect(jsonPath("$.diagnostics[?(@.code == 'ASSET_MISSING')].path").value("//../textures/missing.png"))
                .andExpect(jsonPath("$.diagnostics[?(@.code == 'ASSET_EXTERNAL')]").value(org.hamcrest.Matchers.hasSize(2)))
                .andExpect(jsonPath("$.diagnostics.length()").value(3));
        assertArrayEquals(before, MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(input.blendFile())));
        assertClean();
    }

    @Test
    void rejectsActualInvalidBlendWithFixedHttpMessage() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new MetadataController(blenderMetadataAnalyzer(Duration.ofSeconds(60))))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/projects/1/scenes").param("blendFile", "invalid.blend"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.code").value("METADATA_INVALID_BLEND"))
                .andExpect(jsonPath("$.message").value("선택한 파일을 Blender 프로젝트로 분석할 수 없습니다."));
        assertClean();
    }

    @Test
    void terminatesActualBlenderOnTimeout() throws Exception {
        BusinessException failure = assertThrows(BusinessException.class,
                () -> blenderMetadataAnalyzer(Duration.ofMillis(1)).analyze(1L, "other.blend"));
        assertEquals("METADATA_ANALYSIS_TIMEOUT", failure.getErrorCode().getCode());
        assertEquals(0, failure.getSuppressed().length, () -> java.util.Arrays.toString(failure.getSuppressed()));
        assertClean();
    }

    @Test
    void concurrentFilesAndRepeatedRequestsKeepTheirOwnResults() throws Exception {
        var blenderMetadataAnalyzer = blenderMetadataAnalyzer(Duration.ofSeconds(60));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> blenderMetadataAnalyzer.analyze(1L, "장면 폴더/main.blend"));
            var second = executor.submit(() -> blenderMetadataAnalyzer.analyze(1L, "other.blend"));
            assertEquals(3, first.get(60, TimeUnit.SECONDS).scenes().size());
            var other = second.get(60, TimeUnit.SECONDS);
            assertEquals(2, other.scenes().size());
            assertEquals(45, other.scenes().stream().filter(scene -> scene.name().equals("다른 파일 Scene"))
                    .findFirst().orElseThrow().endFrame());
            assertTrue(other.diagnostics().isEmpty());
        }
        assertTrue(blenderMetadataAnalyzer.analyze(1L, "other.blend").diagnostics().isEmpty());
        assertClean();
    }

    private void assertClean() throws Exception {
        try (var children = Files.walk(directory.resolve("analysis"))) {
            assertEquals(java.util.List.of(directory.resolve("analysis")), children.toList());
        }
    }

    @Test
    void usesConfiguredExternalScriptPathAndFilename() throws Exception {
        Path scriptDirectory = Files.createDirectories(directory.resolve("사용자 스크립트"));
        Path customScript = scriptDirectory.resolve("custom-scene-analysis.py");
        try (var source = getClass().getResourceAsStream("/metadata/analyze.py")) {
            assertNotNull(source);
            String scriptContent = new String(source.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            Files.writeString(customScript, scriptContent.replace("\"name\": scene.name",
                    "\"name\": \"사용자 스크립트:\" + scene.name"));
        }
        var blenderMetadataAnalyzer = blenderMetadataAnalyzer(Duration.ofSeconds(60), customScript.toUri().toString());
        var sceneMetadataResponse = blenderMetadataAnalyzer.analyze(1L, "other.blend");
        assertEquals(2, sceneMetadataResponse.scenes().size());
        assertTrue(sceneMetadataResponse.scenes().stream().allMatch(scene -> scene.name().startsWith("사용자 스크립트:")));
        assertTrue(Files.isRegularFile(customScript));
        assertClean();
    }
}
