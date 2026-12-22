package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.config.S3ReadProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.GlobalExceptionHandler;
import io.rendergrid.server.domain.output.controller.OutputQueryController;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import io.rendergrid.server.domain.output.service.OutputReadService;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputQueryService;
import io.rendergrid.server.domain.output.service.OutputPreviewCacheService;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OutputReadServiceTest {
    private final OutputQueryService queries=mock(OutputQueryService.class);
    private final OutputStorage disk=mock(OutputStorage.class);
    private final S3PutGateway gateway=mock(S3PutGateway.class);
    private final OutputPreviewCacheService cache=mock(OutputPreviewCacheService.class);
    private final ConfirmedOutput output=new ConfirmedOutput(1,2,"PNG",3,Instant.EPOCH,null,null,ResultStorageBackend.S3,"bucket","key","v1","target");
    private OutputReadService reader;
    private ByteArrayInputStream body;
    private static GetObjectResponse getResponse(int status, String version, long size) {
        var builder = GetObjectResponse.builder().versionId(version).contentLength(size);
        builder.sdkHttpResponse(SdkHttpResponse.builder().statusCode(status).build());
        return builder.build();
    }

    @Test void rejectsPartialAndWrongLength() throws Exception {
        for (var response : List.of(getResponse(206, "v1", 3), getResponse(200, "v1", 4))) {
            var input = spy(new ResponseInputStream<>(response, new ByteArrayInputStream(new byte[3])));
            doReturn(input).when(gateway).getVersion("bucket", "key", "v1");
            assertThrows(BusinessException.class, () -> reader.resource(10, output).getInputStream());
            verify(input).abort();
        }
    }

    @BeforeEach void setup() {
        @SuppressWarnings("unchecked") ObjectProvider<S3PutGateway> provider=mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gateway);when(gateway.targetFingerprint()).thenReturn("target");
        reader=new OutputReadService(queries,disk,provider,new S3PutProperties(false,URI.create("http://127.0.0.1:9"),"region","bucket","test","secret",null,0),new S3ReadProperties(true));
        when(queries.get(10,2)).thenReturn(output);when(queries.list(10)).thenReturn(List.of(output));
        var head=HeadObjectResponse.builder().versionId("v1").contentLength(3L);head.sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build());
        when(gateway.headVersion("bucket","key","v1")).thenReturn(head.build());
        when(gateway.getVersion("bucket","key","v1")).thenAnswer(call->{body=spy(new ByteArrayInputStream(new byte[]{1,2,3}));return new ResponseInputStream<>(getResponse(200, "v1", 3L),body);});
    }
    @Test void resourceIsLazyLengthDoesNotReadAndClosedStreamUsesOnlyExactVersion() throws Exception {
        var resource=reader.resource(10,output);verify(gateway,never()).getVersion(anyString(),anyString(),anyString());
        try(var input=resource.getInputStream()){assertArrayEquals(new byte[]{1,2,3},input.readAllBytes());}
        verify(body).close();verify(gateway).getVersion("bucket","key","v1");
    }
    @Test void missingVersionAndWrongTargetFailBeforeRemoteAccess() {
        var invalid=new ConfirmedOutput(1,2,"PNG",3,Instant.EPOCH,null,null,ResultStorageBackend.S3,"bucket","key",null,"target");
        assertThrows(BusinessException.class,()->reader.resource(10,invalid));
        when(gateway.targetFingerprint()).thenReturn("other");assertThrows(BusinessException.class,()->reader.resource(10,output));
        verify(gateway,never()).headVersion(anyString(),anyString(),anyString());verify(gateway,never()).getVersion(anyString(),anyString(),anyString());
    }
    @Test void deletionAfterGetClosesOpenedStreamAndDoesNotRestoreOriginal() throws Exception {
        var resource=reader.resource(10,output);when(queries.get(10,2)).thenThrow(new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND));
        assertThrows(BusinessException.class,resource::getInputStream);verify(body).close();verifyNoInteractions(disk);
    }
    @Test void wrongGetVersionClosesStreamAndKeepsPrimaryAndCleanupFailure() throws Exception {
        var resource=reader.resource(10,output);body=spy(new ByteArrayInputStream(new byte[]{1,2,3}));
        IOException cleanup=new IOException("검증용 close 실패");doThrow(cleanup).when(body).close();
        var failed = spy(new ResponseInputStream<>(getResponse(200, "wrong", 3L),body));
        doThrow(new IllegalStateException("검증용 중단 실패")).when(failed).abort();
        doThrow(cleanup).when(failed).close(); when(gateway.getVersion("bucket","key","v1")).thenReturn(failed);
        var failure=assertThrows(BusinessException.class,resource::getInputStream);assertEquals(2, failure.getSuppressed().length); assertSame(cleanup,failure.getSuppressed()[1]);
    }
    @Test void s3RangeIs416AndPngStreamsWhileExrUsesCache() throws Exception {
        var controller=new OutputQueryController(queries,reader,cache);
        var mvc=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/jobs/10/outputs/2/download").header("Range","bytes=0-1")).andExpect(status().isRequestedRangeNotSatisfiable());
        mvc.perform(get("/api/v1/jobs/10/outputs/2/preview")).andExpect(status().isOk()).andExpect(content().bytes(new byte[]{1,2,3}));verify(body).close();
        when(queries.get(10,2)).thenReturn(new ConfirmedOutput(1,2,"EXR",3,Instant.EPOCH,null,null,ResultStorageBackend.S3,"bucket","key","v1","target"));
        when(cache.open(eq(10L),any())).thenReturn(new ByteArrayInputStream(new byte[]{4}));
        mvc.perform(get("/api/v1/jobs/10/outputs/2/preview")).andExpect(status().isOk()).andExpect(content().bytes(new byte[]{4}));
        verify(cache).open(eq(10L),any());
    }
    @Test void zipFirstGetFailureWritesNoZipBytesAndHttpReturns503() throws Exception {
        when(gateway.getVersion("bucket","key","v1")).thenThrow(new IllegalStateException("검증용 첫 GET 실패"));
        var mvc=MockMvcBuilders.standaloneSetup(new OutputQueryController(queries,reader,cache)).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/jobs/10/outputs/download")).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("OUTPUT_STORAGE_UNAVAILABLE"));
    }
    @Test void headFailurePreventsAnyGet() throws Exception {
        when(gateway.headVersion("bucket","key","v1")).thenThrow(new IllegalStateException("검증용 HEAD 실패"));
        assertThrows(BusinessException.class,()->reader.resource(10,output));verify(gateway,never()).getVersion(anyString(),anyString(),anyString());
    }
    @Test void exactDownloadsSetLengthAndFormatWithoutOpeningLatest() throws Exception {
        var mvc=MockMvcBuilders.standaloneSetup(new OutputQueryController(queries,reader,cache)).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/api/v1/jobs/10/outputs/2/download")).andExpect(status().isOk()).andExpect(content().bytes(new byte[]{1,2,3}))
                .andExpect(header().string("Content-Length","3")).andExpect(header().string("Accept-Ranges","none"));
        when(queries.get(10,2)).thenReturn(new ConfirmedOutput(1,2,"EXR",3,Instant.EPOCH,null,null,ResultStorageBackend.S3,"bucket","key","v1","target"));
        mvc.perform(get("/api/v1/jobs/10/outputs/2/download")).andExpect(status().isOk()).andExpect(content().contentType("image/x-exr"))
                .andExpect(header().string("Content-Disposition","attachment; filename=\"frame-2.exr\""));
    }
    @Test void laterZipGetFailureIsPartialAndClosesAlreadyOpenedStream() throws Exception {
        var second=new ConfirmedOutput(2,3,"PNG",3,Instant.EPOCH,null,null,ResultStorageBackend.S3,"bucket","other","v2","target");
        when(queries.get(10,3)).thenReturn(second);when(queries.list(10)).thenReturn(List.of(output,second));
        var head=HeadObjectResponse.builder().versionId("v2").contentLength(3L);head.sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build());
        when(gateway.headVersion("bucket","other","v2")).thenReturn(head.build());when(gateway.getVersion("bucket","other","v2")).thenThrow(new IllegalStateException("검증용 후속 GET 실패"));
        var response=new MockHttpServletResponse();
        // 첫 항목이 이미 네트워크로 전송된 응답 경계를 대역으로 고정한다.
        doAnswer(call->{response.setCommitted(true);throw new IllegalStateException("검증용 후속 GET 실패");}).when(gateway).getVersion("bucket","other","v2");
        assertThrows(BusinessException.class,()->new OutputQueryController(queries,reader,cache).downloadZip(10,response));
        assertTrue(response.isCommitted());assertTrue(response.getContentAsByteArray().length>0);verify(body).close();
    }
}
