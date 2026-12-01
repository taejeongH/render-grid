package io.rendergrid.server.integration;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/** 자신의 Worker만 격리한다. 비밀값과 본문은 기록하지 않고 서버에는 가짜 중단을 보고하지 않는다. */
final class CandidateRaceProxy implements AutoCloseable {
    private final URI target;
    private final HttpServer server;
    private final ExecutorService executor=Executors.newFixedThreadPool(4);
    private final AtomicBoolean isolated=new AtomicBoolean();
    private final AtomicBoolean firstCheck=new AtomicBoolean(true);
    private final AtomicBoolean pauseHeartbeat=new AtomicBoolean();
    private final AtomicBoolean holdAdopt=new AtomicBoolean(),dropStop=new AtomicBoolean(),dropAck=new AtomicBoolean(),closed=new AtomicBoolean();
    private final AtomicBoolean holdStart=new AtomicBoolean();
    private final boolean isolateFirstCheck;
    private final CompetingAdoptionGate competingGate;
    private final String actor;
    final CountDownLatch candidateReached=new CountDownLatch(1);
    final AtomicInteger forwarded=new AtomicInteger(),blocked=new AtomicInteger();
    final AtomicInteger acceptedChecks=new AtomicInteger(),completedChecks=new AtomicInteger(),cancelResponses=new AtomicInteger();
    final AtomicInteger interruptedReports=new AtomicInteger();
    final AtomicInteger stoppedResponseDrops=new AtomicInteger(),ackResponseDrops=new AtomicInteger();
    final AtomicReference<String> adoptDisposition=new AtomicReference<>();
    final CountDownLatch adoptReached=new CountDownLatch(1),adoptRelease=new CountDownLatch(1);
    final CountDownLatch startReached=new CountDownLatch(1),startRelease=new CountDownLatch(1);
    private final List<Map<String,Object>> events=new CopyOnWriteArrayList<>();

    CandidateRaceProxy(String target,boolean isolateFirstCheck) throws IOException {
        this(target,isolateFirstCheck,null,null);
    }
    CandidateRaceProxy(String target,boolean isolateFirstCheck,CompetingAdoptionGate competingGate,String actor) throws IOException {
        this.target=URI.create(target);this.isolateFirstCheck=isolateFirstCheck;
        this.competingGate=competingGate;this.actor=actor;
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(executor);
        server.createContext("/",exchange->{
            HttpURLConnection connection=null;
            try{
                if(this.isolateFirstCheck && exchange.getRequestURI().getPath().endsWith("/candidate/check") && firstCheck.compareAndSet(true,false)){isolated.set(true);candidateReached.countDown();}
                if(isolated.get() || pauseHeartbeat.get() && exchange.getRequestURI().getPath().endsWith("/heartbeat")){blocked.incrementAndGet();exchange.sendResponseHeaders(503,-1);return;}
                if(exchange.getRequestURI().getPath().endsWith("/start") && holdStart.compareAndSet(true,false)){
                    startReached.countDown();
                    if(!startRelease.await(10,TimeUnit.SECONDS))throw new IOException("검증 start gate 대기 상한 초과");
                    if(closed.get())return;
                }
                if(competingGate!=null && exchange.getRequestURI().getPath().endsWith("/adopt") && !competingGate.await(actor))return;
                if(exchange.getRequestURI().getPath().endsWith("/adopt") && holdAdopt.compareAndSet(true,false)){
                    adoptReached.countDown();
                    if(!adoptRelease.await(10,TimeUnit.SECONDS))throw new IOException("검증 adopt gate 대기 상한 초과");
                    if(closed.get())return;
                }
                connection=(HttpURLConnection)this.target.resolve(exchange.getRequestURI().toString()).toURL().openConnection();
                connection.setRequestMethod(exchange.getRequestMethod());connection.setConnectTimeout(3000);connection.setReadTimeout(10000);connection.setInstanceFollowRedirects(false);
                if(competingGate!=null && exchange.getRequestURI().getPath().endsWith("/adopt"))connection.setRequestProperty("X-RenderGrid-Test-Actor",actor);
                for(var header:exchange.getRequestHeaders().entrySet())if(!header.getKey().equalsIgnoreCase("Host") && !header.getKey().equalsIgnoreCase("Content-Length"))for(String value:header.getValue())connection.addRequestProperty(header.getKey(),value);
                byte[] request=exchange.getRequestBody().readNBytes(16*1024*1024+1);if(request.length>16*1024*1024)throw new IOException("검증 요청 상한 초과");
                if(exchange.getRequestURI().getPath().endsWith("/execution") && new String(request,StandardCharsets.UTF_8).contains("EXECUTION_INTERRUPTED"))interruptedReports.incrementAndGet();
                if(request.length>0){connection.setDoOutput(true);connection.setFixedLengthStreamingMode(request.length);try(var output=connection.getOutputStream()){output.write(request);}}
                int status=connection.getResponseCode();forwarded.incrementAndGet();
                String path=exchange.getRequestURI().getPath();
                String phase=path.endsWith("/candidate/check")?"candidateCheck":path.endsWith("/candidate/stopped")?"physicalStopped":path.endsWith("/result-transfers")?"transferIssue":path.endsWith("/verify")?"verify":path.endsWith("/adopt")?"adopt":path.endsWith("/cancelled")?"cancelledAck":path.endsWith("/execution")?"executionReport":null;
                if(phase!=null && events.size()<256)events.add(Map.of("phase",phase,"status",status,"at",Instant.now().toString()));
                var input=status>=400?connection.getErrorStream():connection.getInputStream();byte[] response;
                try(input){response=input==null?new byte[0]:input.readNBytes(16*1024*1024+1);}if(response.length>16*1024*1024)throw new IOException("검증 응답 상한 초과");
                if(status==204 && path.endsWith("/candidate/stopped") && dropStop.compareAndSet(true,false)){stoppedResponseDrops.incrementAndGet();return;}
                if(status==204 && path.endsWith("/cancelled") && dropAck.compareAndSet(true,false)){ackResponseDrops.incrementAndGet();return;}
                if(status==200){
                    String body=new String(response,StandardCharsets.UTF_8);
                    if(path.endsWith("/adopt"))for(String decision:List.of("ACCEPTED","CANCELLED","ROUND_CHANGED","ALREADY_COMPLETED"))if(body.contains("\""+decision+"\""))adoptDisposition.set(decision);
                    if(exchange.getRequestURI().getPath().endsWith("/candidate/check")){
                        if(body.contains("ACCEPTED"))acceptedChecks.incrementAndGet();
                        if(body.contains("ALREADY_COMPLETED"))completedChecks.incrementAndGet();
                    }
                    if(exchange.getRequestURI().getPath().endsWith("/heartbeat") && body.matches("(?s).*\\\"cancelAttemptIds\\\"\\s*:\\s*\\[\\s*[0-9].*"))cancelResponses.incrementAndGet();
                }
                for(var header:connection.getHeaderFields().entrySet())if(header.getKey()!=null && !header.getKey().equalsIgnoreCase("Content-Length") && !header.getKey().equalsIgnoreCase("Transfer-Encoding"))exchange.getResponseHeaders().put(header.getKey(),header.getValue());
                exchange.sendResponseHeaders(status,status==204?-1:response.length);if(status!=204)exchange.getResponseBody().write(response);
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            finally{if(connection!=null)connection.disconnect();exchange.close();}
        });server.start();
    }
    String base(){return "http://127.0.0.1:"+server.getAddress().getPort();}
    void reconnect(){isolated.set(false);}
    void pauseHeartbeats(boolean pause){pauseHeartbeat.set(pause);}
    List<Map<String,Object>> events(){return List.copyOf(events);}
    void holdNextAdopt(){holdAdopt.set(true);}
    void holdNextStart(){holdStart.set(true);}
    void dropNextStopAndAck(){dropStop.set(true);dropAck.set(true);}
    @Override public void close(){closed.set(true);startRelease.countDown();adoptRelease.countDown();server.stop(0);executor.shutdownNow();}
}
