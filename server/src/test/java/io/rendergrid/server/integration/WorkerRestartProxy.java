package io.rendergrid.server.integration;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.LinkedHashMap;
import tools.jackson.databind.json.JsonMapper;

/** 자체 Worker의 내부 HTTP만 전달하고 지정한 요청 한 건의 응답을 보류한다. URL/인증은 기록하지 않는다. */
final class WorkerRestartProxy implements AutoCloseable {
    enum Gate { AUTH_RESPONSE, VERIFY_REQUEST, FINALIZE_REQUEST, FINALIZE_RESPONSE, MULTIPART_COMPLETE_RESPONSE, STATUS_RESPONSE, STATUS_RELEASE_FORWARD, NONE }
    final CountDownLatch reached=new CountDownLatch(1),release=new CountDownLatch(1);
    private final Map<String,String> backendTimes=new ConcurrentHashMap<>(),forwardTimes=new ConcurrentHashMap<>(),gateFailures=new ConcurrentHashMap<>();
    private final Map<String,AtomicInteger> forwarded=new ConcurrentHashMap<>();
    private final AtomicBoolean closing=new AtomicBoolean();
    private final Map<String,String> errors=new ConcurrentHashMap<>();
    private final Map<String,AtomicInteger> responses=new ConcurrentHashMap<>();
    private final Map<String,AtomicInteger> counts=new ConcurrentHashMap<>();
    private final AtomicBoolean consumed=new AtomicBoolean();
    private final HttpServer server;
    private final ExecutorService executor=Executors.newFixedThreadPool(4);
    private final URI target;
    private final Gate gate;
    private final long forwardWaitMillis;
    WorkerRestartProxy(String target,Gate gate)throws IOException{this(target,gate,20000);}
    WorkerRestartProxy(String target,Gate gate,long forwardWaitMillis) throws IOException {
        if(forwardWaitMillis<1||forwardWaitMillis>20000)throw new IllegalArgumentException("TEST 전달 대기는1~20000ms여야 합니다.");
        this.forwardWaitMillis=forwardWaitMillis;this.target=URI.create(target);this.gate=gate;
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(executor);
        server.createContext("/",exchange->{
            HttpURLConnection connection=null;
            try{
                String path=exchange.getRequestURI().getPath();
                String label=path.endsWith("/status")?"STATUS":path.endsWith("/claim")?"CLAIM":path.endsWith("/finalize")?"FINALIZE":path.endsWith("/complete")&&path.contains("/result-transfers/multipart/")?"MULTIPART_COMPLETE":path.endsWith("/multipart")?"MULTIPART_CREATE":path.endsWith("/candidate/check")?"CANDIDATE_CHECK":path.endsWith("/output")?"HTTP_OUTPUT":null;
                if(label!=null)counts.computeIfAbsent(label,key->new AtomicInteger()).incrementAndGet();
                boolean selected=(gate==Gate.AUTH_RESPONSE && path.endsWith("/result-transfers") || gate==Gate.VERIFY_REQUEST && path.endsWith("/verify")
                        || (gate==Gate.STATUS_RESPONSE || gate==Gate.STATUS_RELEASE_FORWARD) && path.endsWith("/status")
                        || gate==Gate.MULTIPART_COMPLETE_RESPONSE && path.contains("/result-transfers/multipart/") && path.endsWith("/complete")
                        || (gate==Gate.FINALIZE_REQUEST || gate==Gate.FINALIZE_RESPONSE) && path.endsWith("/finalize")) && consumed.compareAndSet(false,true);
                if(selected && (gate==Gate.VERIFY_REQUEST || gate==Gate.FINALIZE_REQUEST)){blockAndDrop();return;}
                connection=(HttpURLConnection)WorkerRestartProxy.this.target.resolve(exchange.getRequestURI().toString()).toURL().openConnection();
                connection.setConnectTimeout(3000);connection.setReadTimeout(10000);connection.setInstanceFollowRedirects(false);connection.setRequestMethod(exchange.getRequestMethod());
                for(var header:exchange.getRequestHeaders().entrySet())if(!header.getKey().equalsIgnoreCase("Host") && !header.getKey().equalsIgnoreCase("Content-Length"))for(String value:header.getValue())connection.addRequestProperty(header.getKey(),value);
                byte[] request=exchange.getRequestBody().readNBytes(16*1024*1024+1);if(request.length>16*1024*1024)throw new IOException("검증 요청 크기 상한 초과");
                if(request.length>0){connection.setDoOutput(true);connection.setFixedLengthStreamingMode(request.length);try(var output=connection.getOutputStream()){output.write(request);}}
                int status=connection.getResponseCode();if(label!=null)responses.computeIfAbsent(label+"_"+status,key->new AtomicInteger()).incrementAndGet();byte[] response;
                var input=status>=400?connection.getErrorStream():connection.getInputStream();
                try(input){response=input==null?new byte[0]:input.readNBytes(16*1024*1024+1);}if(response.length>16*1024*1024)throw new IOException("검증 응답 크기 상한 초과");
                if(label!=null&&status>=400){String code=JsonMapper.builder().build().readTree(response).path("code").asString();if(code!=null&&code.matches("[A-Z0-9_]{1,80}"))errors.put(label,code);}
                if(label!=null)backendTimes.put(label+"_"+status,Instant.now().toString());
                if(selected && status==200){
                    if(gate==Gate.STATUS_RELEASE_FORWARD)blockThenForward();
                    else{blockAndDrop();return;}
                }
                for(var header:connection.getHeaderFields().entrySet())if(header.getKey()!=null && !header.getKey().equalsIgnoreCase("Transfer-Encoding") && !header.getKey().equalsIgnoreCase("Content-Length"))exchange.getResponseHeaders().put(header.getKey(),header.getValue());
                exchange.sendResponseHeaders(status,status==204?-1:response.length);if(status!=204){exchange.getResponseBody().write(response);exchange.getResponseBody().flush();}
                if(label!=null){forwarded.computeIfAbsent(label+"_"+status,key->new AtomicInteger()).incrementAndGet();forwardTimes.put(label+"_"+status,Instant.now().toString());}
            }catch(InterruptedException interrupted){if(gate==Gate.STATUS_RELEASE_FORWARD)gateFailures.put("STATUS_RELEASE_FORWARD","INTERRUPTED");Thread.currentThread().interrupt();}
            catch(IOException failure){if(gate==Gate.STATUS_RELEASE_FORWARD)gateFailures.putIfAbsent("STATUS_RELEASE_FORWARD","IO_FAILURE");throw failure;}
            finally{if(connection!=null)connection.disconnect();exchange.close();}
        });server.start();
    }
    /** 이 gate만 응답을 보류했다가 그대로 전달한다. 기존 drop gate의 의미는 유지한다. */
    private void blockThenForward()throws InterruptedException,IOException{
        reached.countDown();if(!release.await(forwardWaitMillis,TimeUnit.MILLISECONDS)){gateFailures.put("STATUS_RELEASE_FORWARD","TIMEOUT");throw new IOException("status 전달 보류의 제한 시간이 지났습니다.");}
        if(closing.get()){gateFailures.put("STATUS_RELEASE_FORWARD","CLOSED");throw new IOException("종료 중인 status gate는 응답을 전달하지 않습니다.");}
    }
    Map<String,Integer> forwardedResponses(){var result=new LinkedHashMap<String,Integer>();forwarded.forEach((key,value)->result.put(key,value.get()));return result;}
    Map<String,String> backendResponseTimes(){return Map.copyOf(backendTimes);}
    Map<String,String> forwardResponseTimes(){return Map.copyOf(forwardTimes);}
    Map<String,String> gateFailures(){return Map.copyOf(gateFailures);}
    private void blockAndDrop() throws InterruptedException {reached.countDown();if(!release.await(20,TimeUnit.SECONDS))throw new IllegalStateException("검증 barrier 대기 상한 초과");}
    Map<String,String> errorCodes(){return Map.copyOf(errors);}
    Map<String,Integer> responses(){var result=new LinkedHashMap<String,Integer>();responses.forEach((key,value)->result.put(key,value.get()));return result;}
    Map<String,Integer> counts(){var result=new LinkedHashMap<String,Integer>();counts.forEach((key,value)->result.put(key,value.get()));return result;}
    String base(){return "http://127.0.0.1:"+server.getAddress().getPort();}
    @Override public void close(){closing.set(true);if(gate==Gate.STATUS_RELEASE_FORWARD&&reached.getCount()==0&&release.getCount()>0)gateFailures.putIfAbsent("STATUS_RELEASE_FORWARD","CLOSED");release.countDown();server.stop(0);executor.shutdownNow();}
}
