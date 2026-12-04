package io.rendergrid.server.diagnostics;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.output.service.S3MultipartGateway;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/** 전용 진단 main에서만 명시적으로 불러오는 관측기다. 제품 설정에는 등록하지 않는다. */
@TestConfiguration(proxyBeanMethods=false)
@Profile("transfer-server-spans")
class TransferServerSpans {
    static final TransferSpanCollector COLLECTOR=new TransferSpanCollector(4096);
    static Path root;
    private static final AtomicLong REQUESTS=new AtomicLong();
    private static final JsonMapper JSON=JsonMapper.builder().build();

    @Bean @Primary OutputStorage measuredStorage(RenderGridProperties properties,OutputValidator validator) {
        return new OutputStorage(properties,validator){
            @Override public Path stage(InputStream input)throws IOException {
                long[] bytes={0};InputStream counted=new InputStream(){
                    @Override public int read()throws IOException {int value=input.read();if(value>=0)bytes[0]++;return value;}
                    @Override public int read(byte[] b,int o,int l)throws IOException {int n=input.read(b,o,l);if(n>0)bytes[0]+=n;return n;}
                };
                var context=TransferSpanCollector.CONTEXT.get();long start=COLLECTOR.now(),cpu=COLLECTOR.cpu();String failure=null;
                try{return super.stage(counted);}catch(IOException | RuntimeException | Error error){failure=error.getClass().getSimpleName();throw error;}
                finally{if(context!=null)COLLECTOR.add(context,"storage.stage_including_copy_force",start,cpu,TransactionSynchronizationManager.isActualTransactionActive(),failure,bytes[0],null);}
            }
            @Override public String validate(Path file)throws IOException {return io("storage.validate",()->super.validate(file));}
            @Override public void install(long id,Path staged)throws IOException {io("storage.install_move_or_mismatch",()->{super.install(id,staged);return null;});}
            @Override public Optional<StoredOutput> inspect(long id)throws IOException {return io("storage.inspect_including_validate",()->super.inspect(id));}
        };
    }
    @FunctionalInterface private interface IoCall<T>{T run()throws IOException;}
    private static <T>T io(String name,IoCall<T> call)throws IOException {
        try{return COLLECTOR.span(name,call::run);}catch(IOException | RuntimeException | Error failure){throw failure;}catch(Throwable unexpected){throw new IOException("TEST 파일 span 호출 실패",unexpected);}
    }

    @Bean static BeanPostProcessor measuredBoundaries(){
        return new BeanPostProcessor(){
            @Override public Object postProcessAfterInitialization(Object bean,String name){
                boolean project=bean instanceof ProjectRepository,job=bean instanceof JobRepository,gateway=bean instanceof S3PutGateway||bean instanceof S3MultipartGateway;
                boolean service=Set.of("outputService","resultTransferPutService","resultTransferVerifyService","resultTransferFinalizeService","resultTransferMultipartService").contains(name);
                if(!(project||job||gateway||service))return bean;
                ProxyFactory factory=new ProxyFactory(bean);
                if(!(project||job))factory.setProxyTargetClass(true);
                factory.addAdvice((MethodInterceptor) invocation->{
                    String method=invocation.getMethod().getName();
                    if(TransferSpanCollector.CONTEXT.get()==null)return invocation.proceed();
                    if((project||job) && method.equals("findByIdForUpdate")){
                        Object value=COLLECTOR.span((project?"project":"job")+".for_update_call_including_sql_wait",invocation::proceed);
                        if(value instanceof Optional<?> found && found.isPresent())lockTail(project?"project":"job");return value;
                    }
                    if(gateway && Set.of("requireVersioning","presign","headVersion","getVersion","create","presignPart","list","complete").contains(method))return COLLECTOR.span("s3."+method,invocation::proceed);
                    if(service && Set.of("upload","complete","completeVerifiedS3","issue","verify","finalizeNormal","requireTransferSource","create","partUrls").contains(method))return COLLECTOR.span(name+"."+method+"_proxy_inclusive",invocation::proceed);
                    return invocation.proceed();
                });return factory.getProxy();
            }
        };
    }
    private static void lockTail(String name){
        if(!TransactionSynchronizationManager.isSynchronizationActive() || !TransactionSynchronizationManager.isActualTransactionActive())return;
        if(TransactionSynchronizationManager.getSynchronizations().stream().anyMatch(s->s instanceof LockTail tail && tail.name.equals(name)))return;
        TransactionSynchronizationManager.registerSynchronization(new LockTail(name));
    }
    private static final class LockTail implements TransactionSynchronization {
        final String name;final TransferSpanCollector.Context context=TransferSpanCollector.CONTEXT.get();
        final long started=COLLECTOR.now(),cpu=COLLECTOR.cpu();
        final long threadId=Thread.currentThread().threadId();
        LockTail(String name){this.name=name;}
        private long sameThreadCpu(){return Thread.currentThread().threadId()==threadId?cpu:-1;}
        @Override public void beforeCompletion(){COLLECTOR.add(context,name+".locked_work_lower_bound_until_before_completion",started,sameThreadCpu(),true,null,null,null);}
        @Override public void afterCompletion(int status){COLLECTOR.add(context,name+".after_lock_return_until_after_completion_not_exact_hold",started,sameThreadCpu(),true,null,null,null);}
    }

    @Bean FilterRegistrationBean<BodyCounter> countedBodies(){return new FilterRegistrationBean<>(new BodyCounter());}
    static String operation(String method,String uri){
        if(uri.endsWith("/download"))return "READER_DOWNLOAD";
        if(method.equals("PUT") && uri.endsWith("/output"))return "DISK_OUTPUT_UPLOAD";
        if(uri.endsWith("/result-transfers"))return "S3_AUTHORIZE";
        if(uri.endsWith("/verify"))return "S3_VERIFY";
        if(uri.endsWith("/finalize"))return "S3_FINALIZE";
        if(uri.endsWith("/multipart"))return "S3_MULTIPART_AUTHORIZE";
        if(uri.contains("/multipart/")&&uri.endsWith("/complete"))return "S3_MULTIPART_COMPLETE";
        if(uri.endsWith("/complete"))return "DISK_COMPLETE";
        return "CONTROL_OTHER";
    }
    static class BodyCounter extends OncePerRequestFilter {
        @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws ServletException,IOException {
            String sample=JSON.readTree(Files.readString(root.resolve("active-sample.json"))).path("sampleId").asString();
            if(!sample.matches("((b[1-3]|w0)-)?(HTTP_DISK|S3_PUT|S3_MULTIPART)"))throw new IOException("TEST 표본 식별자가 유효하지 않습니다.");
            var context=new TransferSpanCollector.Context(sample,operation(request.getMethod(),request.getRequestURI()),REQUESTS.incrementAndGet());
            TransferSpanCollector.CONTEXT.set(context);long start=COLLECTOR.now(),cpu=COLLECTOR.cpu();String failure=null;
            CountingRequest countedRequest=new CountingRequest(request);CountingResponse countedResponse=new CountingResponse(response);
            try{chain.doFilter(countedRequest,countedResponse);}catch(IOException | ServletException | RuntimeException | Error error){failure=error.getClass().getSimpleName();throw error;}
            finally {
                Long written=countedResponse.writerBypassed || !countedResponse.opened && response.getStatus()!=204?null:countedResponse.bytes;
                try{COLLECTOR.add(context,"http.servlet_inclusive",start,cpu,false,failure,countedRequest.readerBypassed?null:countedRequest.bytes,written);}
                finally{TransferSpanCollector.CONTEXT.remove();}
            }
        }
    }
    static final class CountingRequest extends HttpServletRequestWrapper {
        long bytes;boolean readerBypassed;ServletInputStream counted;
        CountingRequest(HttpServletRequest request){super(request);}
        @Override public BufferedReader getReader()throws IOException {readerBypassed=true;return super.getReader();}
        @Override public ServletInputStream getInputStream()throws IOException {
            if(counted!=null)return counted;ServletInputStream input=super.getInputStream();
            counted=new ServletInputStream(){
                @Override public int read()throws IOException {int n=input.read();if(n>=0)bytes++;return n;}
                @Override public int read(byte[] b,int o,int l)throws IOException {int n=input.read(b,o,l);if(n>0)bytes+=n;return n;}
                @Override public boolean isFinished(){return input.isFinished();}
                @Override public boolean isReady(){return input.isReady();}
                @Override public void setReadListener(ReadListener listener){input.setReadListener(listener);}
                @Override public void close()throws IOException {input.close();}
            };return counted;
        }
    }
    static final class CountingResponse extends HttpServletResponseWrapper {
        long bytes;boolean writerBypassed,opened;ServletOutputStream counted;
        CountingResponse(HttpServletResponse response){super(response);}
        @Override public PrintWriter getWriter()throws IOException {writerBypassed=true;return super.getWriter();}
        @Override public ServletOutputStream getOutputStream()throws IOException {
            if(counted!=null)return counted;ServletOutputStream output=super.getOutputStream();opened=true;
            counted=new ServletOutputStream(){
                @Override public void write(int value)throws IOException {output.write(value);bytes++;}
                @Override public void write(byte[] b,int o,int l)throws IOException {output.write(b,o,l);bytes+=l;}
                @Override public boolean isReady(){return output.isReady();}
                @Override public void setWriteListener(WriteListener listener){output.setWriteListener(listener);}
                @Override public void flush()throws IOException {output.flush();}
                @Override public void close()throws IOException {output.close();}
            };return counted;
        }
    }
}
