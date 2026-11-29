package io.rendergrid.server;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.config.MetadataProperties;
import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.config.S3ReadProperties;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.MetadataQueueProperties;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({RenderGridProperties.class, MetadataProperties.class, MetadataQueueProperties.class, WorkerProperties.class, SchedulingProperties.class, S3PutProperties.class, S3ReadProperties.class})
public class ServerApplication {
    @Bean
    Clock clock() { return Clock.systemUTC(); }
    public static void main(String[] args) {
        SpringApplication.run(ServerApplication.class, args);
    }
}
