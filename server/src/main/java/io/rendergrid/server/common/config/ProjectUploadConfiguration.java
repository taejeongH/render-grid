package io.rendergrid.server.common.config;

import jakarta.servlet.MultipartConfigElement;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ProjectUploadProperties.class)
public class ProjectUploadConfiguration {
    @Bean
    MultipartConfigElement multipartConfigElement(ProjectUploadProperties properties) {
        // 파일 본문은 디스크에 저장하고 multipart 경계와 헤더에 1 MiB를 허용한다.
        long size = properties.maxArchiveSize().toBytes();
        return new MultipartConfigElement("", size, size + 1024 * 1024, 0);
    }
}
