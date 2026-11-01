package io.rendergrid.server.common.exception;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.context.annotation.Profile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartException;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GlobalExceptionHandlerTest {
    MockMvc mvc;
    TestController controller;

    @RestController
    @Profile("exception-handler-test")
    @RequestMapping("/errors")
    static class TestController {
        final IOException infrastructureFailure = new IOException("테스트 저장 장애", new IOException("원본 디스크 오류"));
        final MultipartException multipartFailure = new MultipartException("테스트 multipart 저장 장애",
                new FileSystemException("테스트 임시 파일"));
        final IOException validationCause = new IOException("테스트 내부 ZIP 오류: /private/project/archive.zip");
        final BusinessException businessFailure = new BusinessException(ProjectErrorCode.PROJECT_INVALID_ARCHIVE, validationCause);

        @GetMapping("/business")
        void business() { throw new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND); }

        @GetMapping("/business-with-cause")
        void businessWithCause() { throw businessFailure; }

        @GetMapping("/infrastructure")
        void infrastructure() throws IOException { throw infrastructureFailure; }

        @GetMapping("/multipart")
        void multipart() { throw multipartFailure; }

        @PostMapping(value = "/json", consumes = MediaType.APPLICATION_JSON_VALUE)
        void json(@RequestBody Map<String, String> body) {}
    }

    @BeforeEach
    void setup() {
        controller = new TestController();
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void usesDomainErrorCodesWithTheCommonResponseFormat() throws Exception {
        mvc.perform(get("/errors/business")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROJECT_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("프로젝트를 찾을 수 없습니다."))
                .andExpect(result -> assertInstanceOf(BusinessException.class, result.getResolvedException()));
    }

    @Test
    void retainsInfrastructureCauseAndCleanupFailureInServerLogs() throws Exception {
        var cleanup = new IOException("테스트 임시 파일 정리 실패");
        controller.infrastructureFailure.addSuppressed(cleanup);
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            mvc.perform(get("/errors/infrastructure")).andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                    .andExpect(jsonPath("$.message").value("서버 내부 오류가 발생했습니다."))
                    .andExpect(result -> assertSame(controller.infrastructureFailure, result.getResolvedException()));
            var logged = appender.list.stream().map(ILoggingEvent::getThrowableProxy)
                    .filter(ThrowableProxy.class::isInstance).map(ThrowableProxy.class::cast)
                    .map(ThrowableProxy::getThrowable).findFirst().orElseThrow();
            assertSame(controller.infrastructureFailure, logged);
            assertEquals("원본 디스크 오류", logged.getCause().getMessage());
            assertSame(cleanup, logged.getSuppressed()[0]);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void preservesBusinessCauseAndLogsItWithoutExposingInternalDetails() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            mvc.perform(get("/errors/business-with-cause")).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("PROJECT_INVALID_ARCHIVE"))
                    .andExpect(jsonPath("$.message").value("비어 있지 않은 올바른 ZIP 파일을 업로드해야 합니다."))
                    .andExpect(jsonPath("$.cause").doesNotExist()).andExpect(jsonPath("$.stackTrace").doesNotExist())
                    .andExpect(result -> assertSame(controller.businessFailure, result.getResolvedException()));
            assertSame(controller.validationCause, controller.businessFailure.getCause());
            var logged = appender.list.stream().map(ILoggingEvent::getThrowableProxy)
                    .filter(ThrowableProxy.class::isInstance).map(ThrowableProxy.class::cast)
                    .map(ThrowableProxy::getThrowable).findFirst().orElseThrow();
            assertSame(controller.businessFailure, logged);
            assertSame(controller.validationCause, logged.getCause());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void treatsMultipartDiskFailuresAsInfrastructureErrors() throws Exception {
        mvc.perform(get("/errors/multipart")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(result -> assertSame(controller.multipartFailure, result.getResolvedException()));
    }

    @Test
    void preservesFrameworkStatusAndHeadersWithTheCommonBody() throws Exception {
        mvc.perform(post("/errors/business")).andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "GET"))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(post("/errors/json").contentType(MediaType.TEXT_PLAIN).content("테스트"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(post("/errors/json").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mvc.perform(get("/errors/missing")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }
}
