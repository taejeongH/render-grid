package io.rendergrid.server.integration;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicInteger;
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
}
