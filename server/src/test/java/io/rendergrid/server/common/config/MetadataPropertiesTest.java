package io.rendergrid.server.common.config;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.junit.jupiter.api.Assertions.*;

class MetadataPropertiesTest {
    private final ApplicationContextRunner applicationContextRunner = new ApplicationContextRunner()
            .withUserConfiguration(MetadataConfiguration.class);

    @Test
    void bindsDefaultAndConfiguredScriptLocations() {
        applicationContextRunner.run(context -> {
            assertNull(context.getStartupFailure());
            MetadataProperties metadataProperties = context.getBean(MetadataProperties.class);
            assertEquals(Duration.ofSeconds(60), metadataProperties.timeout());
            assertEquals("classpath:/metadata/analyze.py", metadataProperties.scriptLocation());
        });
        applicationContextRunner.withPropertyValues("rendergrid.metadata.timeout=90s",
                "rendergrid.metadata.script-location=file:./scripts/custom-analysis.py").run(context -> {
                    assertNull(context.getStartupFailure());
                    MetadataProperties metadataProperties = context.getBean(MetadataProperties.class);
                    assertEquals(Duration.ofSeconds(90), metadataProperties.timeout());
                    assertEquals("file:./scripts/custom-analysis.py", metadataProperties.scriptLocation());
                });
    }

    @Test
    void rejectsMissingOrBlankScriptLocations() {
        for (String scriptLocation : new String[]{null, "", " "}) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> new MetadataProperties(Duration.ofSeconds(60), scriptLocation));
            assertEquals("Metadata 분석 스크립트 위치와 파일명을 설정해야 합니다.", failure.getMessage());
        }
        applicationContextRunner.withPropertyValues("rendergrid.metadata.script-location=")
                .run(context -> assertNotNull(context.getStartupFailure()));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(MetadataProperties.class)
    static class MetadataConfiguration {}
}
