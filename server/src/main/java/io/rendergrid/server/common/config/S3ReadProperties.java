package io.rendergrid.server.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 업로드 허가를 꺼도 기존 확정 결과 읽기를 별도로 유지할 수 있다. */
@ConfigurationProperties("rendergrid.s3-read")
public record S3ReadProperties(boolean testEnabled) {}
