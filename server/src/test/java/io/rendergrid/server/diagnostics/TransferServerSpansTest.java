package io.rendergrid.server.diagnostics;

import java.io.IOException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

class TransferServerSpansTest {
    @Test void multipart_labels_and_warmup_are_not_disk_complete() {
        assertEquals("S3_MULTIPART_AUTHORIZE",TransferServerSpans.operation("POST","/api/v1/internal/attempts/1/result-transfers/multipart"));
        assertEquals("S3_MULTIPART_COMPLETE",TransferServerSpans.operation("POST","/api/v1/internal/attempts/1/result-transfers/multipart/id/complete"));
        assertEquals("DISK_COMPLETE",TransferServerSpans.operation("POST","/api/v1/internal/attempts/1/complete"));
    }
    @TempDir Path root;
    @AfterEach void clear(){TransferSpanCollector.CONTEXT.remove();}
    @SuppressWarnings("unchecked") private List<Map<String,Object>> rows(TransferSpanCollector collector){return (List<Map<String,Object>>)collector.snapshot().get("rows");}
    @Test void disabled_does_not_evaluate_sensors()throws Throwable {
        TransferSpanCollector collector=new TransferSpanCollector(1,()->{throw new AssertionError();},()->{throw new AssertionError();});
        assertEquals("same",collector.span("disabled",()->"same"));assertTrue(rows(collector).isEmpty());
    }
    @Test void failure_records_elapsed_and_keeps_original() {
        AtomicLong clock=new AtomicLong();TransferSpanCollector collector=new TransferSpanCollector(4,()->clock.addAndGet(1000000),()->-1);
        TransferSpanCollector.CONTEXT.set(new TransferSpanCollector.Context("HTTP_DISK","DISK_OUTPUT_UPLOAD",1));
        IOException original=new IOException("대역 원인");
        assertSame(original,assertThrows(IOException.class,()->collector.span("storage",()->{throw original;})));
        assertNull(rows(collector).getFirst().get("threadCpuMs"));assertEquals("IOException",rows(collector).getFirst().get("failureType"));
        assertEquals(1.,rows(collector).getFirst().get("elapsedMs"));
    }
    @Test void bounded_concurrent_collection()throws Exception {
        TransferSpanCollector collector=new TransferSpanCollector(10,()->1,()->1);
        try(var pool=Executors.newFixedThreadPool(4)){
            var futures=pool.invokeAll(Collections.nCopies(4,()->{
                var context=new TransferSpanCollector.Context("S3_PUT","S3_VERIFY",1);
                for(int i=0;i<100;i++)collector.add(context,"test",0,0,false,null,null,null);return 0;
            }));for(var future:futures)future.get();
        }
        assertEquals(10,rows(collector).size());assertEquals(390L,collector.snapshot().get("droppedRows"));
        assertThrows(IllegalArgumentException.class,()->new TransferSpanCollector(0));
    }
    @Test void body_read_eof_and_repeated_stream_are_counted_once()throws Exception {
        var request=new MockHttpServletRequest();request.setContent(new byte[]{1,2,3,4});
        var counted=new TransferServerSpans.CountingRequest(request);var input=counted.getInputStream();
        assertSame(input,counted.getInputStream());assertEquals(1,input.read());assertEquals(3,input.read(new byte[8]));assertEquals(-1,input.read());
        assertEquals(4,counted.bytes);
    }
    @Test void skip_counts_actual_read_and_reader_bypass_is_explicit()throws Exception {
        var request=new MockHttpServletRequest();request.setContent(new byte[]{1,2,3,4});
        var counted=new TransferServerSpans.CountingRequest(request);
        // 기본 skip은 실제 read로 구현될 수 있어 실제 wrapper 호출량만 기록한다.
        counted.getInputStream().skip(2);assertEquals(2,counted.bytes);
        var bypass=new TransferServerSpans.CountingRequest(new MockHttpServletRequest());bypass.getReader();assertTrue(bypass.readerBypassed);
    }
    @Test void response_write_and_failure_do_not_invent_bytes()throws Exception {
        var response=new TransferServerSpans.CountingResponse(new MockHttpServletResponse());var out=response.getOutputStream();
        out.write(new byte[]{1,2,3});out.write(4);assertEquals(4,response.bytes);
        assertSame(out,response.getOutputStream());
        var bypass=new TransferServerSpans.CountingResponse(new MockHttpServletResponse());bypass.getWriter();assertTrue(bypass.writerBypassed);
        IOException original=new IOException("대역 출력 실패");
        var failed=new TransferServerSpans.CountingResponse(new MockHttpServletResponse(){
            @Override public ServletOutputStream getOutputStream(){return new ServletOutputStream(){
                @Override public void write(int value)throws IOException {throw original;}
                @Override public boolean isReady(){return true;}
                @Override public void setWriteListener(WriteListener listener){}
            };}
        });
        assertSame(original,assertThrows(IOException.class,()->failed.getOutputStream().write(1)));assertEquals(0,failed.bytes);
    }
    @Test void filter_failure_clears_context_and_keeps_original()throws Exception {
        TransferServerSpans.root=root;Files.writeString(root.resolve("active-sample.json"),"{\"sampleId\":\"HTTP_DISK\"}");
        IOException original=new IOException("대역 필터 실패");
        var request=new MockHttpServletRequest("PUT","/private/output");request.setContent(new byte[]{1,2,3});
        assertSame(original,assertThrows(IOException.class,()->new TransferServerSpans.BodyCounter().doFilterInternal(
            request,new MockHttpServletResponse(),(a,b)->{a.getInputStream().read();b.getOutputStream().write(new byte[2]);throw original;})));
        assertNull(TransferSpanCollector.CONTEXT.get());
        var row=TransferServerSpans.COLLECTOR.snapshot();
        @SuppressWarnings("unchecked") var recorded=(List<Map<String,Object>>)row.get("rows");
        assertEquals(1L,recorded.getLast().get("observedReadBytes"));assertEquals(2L,recorded.getLast().get("observedWrittenBytes"));
    }
    @Test void async_dispatch_is_not_claimed_as_synchronous_body_measurement()throws Exception {
        var request=new MockHttpServletRequest();request.setDispatcherType(DispatcherType.ASYNC);
        AtomicLong reached=new AtomicLong();new TransferServerSpans.BodyCounter().doFilter(request,new MockHttpServletResponse(),(a,b)->reached.incrementAndGet());
        assertEquals(1,reached.get());assertNull(TransferSpanCollector.CONTEXT.get());
    }
    @Test void proxy_keeps_original_advice_and_action() {
        ProxyFactory first=new ProxyFactory(new SampleService());first.setProxyTargetClass(true);AtomicLong advised=new AtomicLong();
        first.addAdvice((MethodInterceptor)call->{advised.incrementAndGet();return call.proceed();});
        Object wrapped=TransferServerSpans.measuredBoundaries().postProcessAfterInitialization(first.getProxy(),"outputService");
        TransferSpanCollector.CONTEXT.set(new TransferSpanCollector.Context("HTTP_DISK","DISK_COMPLETE",1));
        assertEquals(7,((SampleService)wrapped).complete());assertEquals(1,advised.get());
    }
    @Test void route_classification_never_exports_uri() {
        assertEquals("DISK_OUTPUT_UPLOAD",TransferServerSpans.operation("PUT","/api/v1/internal/attempts/123/output"));
        assertEquals("S3_VERIFY",TransferServerSpans.operation("POST","/api/v1/internal/attempts/123/result-transfers/private/verify"));
        assertEquals("READER_DOWNLOAD",TransferServerSpans.operation("GET","/api/v1/jobs/1/outputs/1/download"));
    }
    static class SampleService {public int complete(){return 7;}}
}
