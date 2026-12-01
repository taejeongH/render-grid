package io.rendergrid.server.integration;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CandidateRaceProxyTest {
    @Test void stopsOnlyAtCheckAndReconnectDoesNotForgeStoppedOrRepeatIsolation() throws Exception {
        AtomicInteger calls=new AtomicInteger();var backend=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        backend.createContext("/",exchange->{calls.incrementAndGet();exchange.sendResponseHeaders(204,-1);exchange.close();});backend.start();
        try(var proxy=new CandidateRaceProxy("http://127.0.0.1:"+backend.getAddress().getPort(),true);var client=HttpClient.newHttpClient()){
            assertEquals(204,post(client,proxy,"/candidate/stopped"));
            assertEquals(503,post(client,proxy,"/candidate/check"));assertEquals(0,proxy.candidateReached.getCount());
            assertEquals(503,post(client,proxy,"/heartbeat"));assertEquals(1,calls.get());
            proxy.reconnect();assertEquals(204,post(client,proxy,"/candidate/check"));assertEquals(204,post(client,proxy,"/heartbeat"));assertEquals(3,calls.get());assertEquals(2,proxy.blocked.get());
        }finally{backend.stop(0);}
    }
    private int post(HttpClient client,CandidateRaceProxy proxy,String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(proxy.base()+path)).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding()).statusCode();
    }
    @Test void adoptGatePrecedesBackendAndResponseDropFollowsExactlyOneCommit() throws Exception {
        AtomicInteger calls=new AtomicInteger();var backend=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        backend.createContext("/",exchange->{calls.incrementAndGet();exchange.sendResponseHeaders(204,-1);exchange.close();});backend.start();
        try(var proxy=new CandidateRaceProxy("http://127.0.0.1:"+backend.getAddress().getPort(),false);var client=HttpClient.newHttpClient();var executor=Executors.newSingleThreadExecutor()){
            proxy.holdNextAdopt();var pending=executor.submit(()->post(client,proxy,"/adopt"));assertTrue(proxy.adoptReached.await(3,TimeUnit.SECONDS));assertEquals(0,calls.get());
            assertEquals(204,post(client,proxy,"/adopt"));assertEquals(1,calls.get());
            proxy.adoptRelease.countDown();assertEquals(204,pending.get(3,TimeUnit.SECONDS));assertEquals(2,calls.get());
            proxy.dropNextStopAndAck();
            assertThrows(Exception.class,()->post(client,proxy,"/candidate/stopped"));assertEquals(3,calls.get());assertEquals(1,proxy.stoppedResponseDrops.get());
            assertEquals(204,post(client,proxy,"/candidate/stopped"));assertEquals(4,calls.get());
            assertThrows(Exception.class,()->post(client,proxy,"/cancelled"));assertEquals(5,calls.get());assertEquals(1,proxy.ackResponseDrops.get());
            assertEquals(204,post(client,proxy,"/cancelled"));assertEquals(6,calls.get());
        }finally{backend.stop(0);}
    }
    @Test void sharedGateKeepsBothHttpRequestsBeforeBackendUntilSingleRelease() throws Exception {
        AtomicInteger calls=new AtomicInteger();var backend=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        backend.createContext("/",exchange->{assertTrue(Set.of("A","B").contains(exchange.getRequestHeaders().getFirst("X-RenderGrid-Test-Actor")));calls.incrementAndGet();exchange.sendResponseHeaders(204,-1);exchange.close();});backend.start();
        try(var gate=new CompetingAdoptionGate();var a=new CandidateRaceProxy("http://127.0.0.1:"+backend.getAddress().getPort(),false,gate,"A");var b=new CandidateRaceProxy("http://127.0.0.1:"+backend.getAddress().getPort(),false,gate,"B");var executor=Executors.newFixedThreadPool(2);var client=HttpClient.newHttpClient()){
            var first=executor.submit(()->post(client,a,"/adopt"));var second=executor.submit(()->post(client,b,"/adopt"));assertTrue(gate.bothArrived.await(2,TimeUnit.SECONDS));assertEquals(0,calls.get());gate.releaseTogether();assertEquals(204,first.get(2,TimeUnit.SECONDS));assertEquals(204,second.get(2,TimeUnit.SECONDS));assertEquals(2,calls.get());
        }finally{backend.stop(0);}
    }
    @Test void prelaunchGateDoesNotAuthorizeStartUntilInputInspectionFinishes() throws Exception {
        AtomicInteger calls=new AtomicInteger();var backend=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        backend.createContext("/",exchange->{calls.incrementAndGet();exchange.sendResponseHeaders(204,-1);exchange.close();});backend.start();
        try(var proxy=new CandidateRaceProxy("http://127.0.0.1:"+backend.getAddress().getPort(),false);var client=HttpClient.newHttpClient();var executor=Executors.newSingleThreadExecutor()){
            proxy.holdNextStart();var pending=executor.submit(()->post(client,proxy,"/start"));assertTrue(proxy.startReached.await(2,TimeUnit.SECONDS));assertEquals(0,calls.get());proxy.startRelease.countDown();assertEquals(204,pending.get(2,TimeUnit.SECONDS));assertEquals(1,calls.get());
        }finally{backend.stop(0);}
    }
}
