package io.rendergrid.server.common.config;

import java.nio.file.Files;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class StorageInitializer implements ApplicationRunner {
    private final RenderGridProperties properties;

    public StorageInitializer(RenderGridProperties properties) {
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        Files.createDirectories(properties.projectsDirectory());
        Files.createDirectories(properties.outputsDirectory());
        Files.createDirectories(properties.analysisDirectory());
    }
}
