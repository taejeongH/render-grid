package io.rendergrid.server.common.config;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorkerPropertiesTest {
    private final ApplicationContextRunner applicationContextRunner = new ApplicationContextRunner()
            .withUserConfiguration(WorkerConfiguration.class)
            .withPropertyValues("rendergrid.worker.api-token=test-token");

    @Test
    void bindsDetectionDefaultsWithOrWithoutApplicationYaml() {
        applicationContextRunner.run(context -> assertDetectionDefaults(context.getBean(WorkerProperties.class)));
        applicationContextRunner.withInitializer(new ConfigDataApplicationContextInitializer())
                .run(context -> assertDetectionDefaults(context.getBean(WorkerProperties.class)));
        assertDetectionDefaults(new WorkerProperties("test-token", Duration.ofSeconds(60)));
    }

    @Test
    void applicationYamlResolvesConfiguredDetectionBatchSize() {
        applicationContextRunner.withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("WORKER_DETECTION_BATCH_SIZE=37")
                .run(context -> assertEquals(37, context.getBean(WorkerProperties.class).detectionBatchSize()));
    }

    private void assertDetectionDefaults(WorkerProperties workerProperties) {
        assertEquals(Duration.ofSeconds(5), workerProperties.detectionDelay());
        assertEquals(200, workerProperties.detectionBatchSize());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WorkerProperties.class)
    static class WorkerConfiguration {}
}
