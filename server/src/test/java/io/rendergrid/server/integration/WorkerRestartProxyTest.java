package io.rendergrid.server.integration;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class WorkerRestartProxyTest {
    @Test void status_success_does_not_count_as_finalizer_denial()throws Exception{
        var backend=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);backend.createContext("/",exchange->{boolean finish=exchange.getRequestURI().getPath().endsWith("/finalize");byte[] body=(finish?"{\"code\":\"TASK_OWNERSHIP_INVALID\"}":"{}").getBytes();exchange.sendResponseHeaders(finish?409:200,body.length);exchange.getResponseBody().write(body);exchange.close();});backend.start();
        try(var proxy=new WorkerRestartProxy("http://127.0.0.1:"+backend.getAddress().getPort(),WorkerRestartProxy.Gate.NONE);var client=HttpClient.newHttpClient()){
            assertEquals(200,client.send(HttpRequest.newBuilder(URI.create(proxy.base()+"/status")).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding()).statusCode());assertEquals(0,proxy.responses().getOrDefault("FINALIZE_409",0));
            assertEquals(409,client.send(HttpRequest.newBuilder(URI.create(proxy.base()+"/finalize")).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding()).statusCode());assertEquals(1,proxy.responses().get("FINALIZE_409"));
        }finally{backend.stop(0);}
    }
    @Test void denial_records_only_fixed_label_status_and_error_code()throws Exception{
        var backend=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);backend.createContext("/",exchange->{byte[] body="{\"code\":\"TASK_OWNERSHIP_INVALID\",\"message\":\"private-diagnostic\"}".getBytes();exchange.sendResponseHeaders(409,body.length);exchange.getResponseBody().write(body);exchange.close();});backend.start();
        try(var proxy=new WorkerRestartProxy("http://127.0.0.1:"+backend.getAddress().getPort(),WorkerRestartProxy.Gate.NONE);var client=HttpClient.newHttpClient()){
            var response=client.send(HttpRequest.newBuilder(URI.create(proxy.base()+"/status")).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());assertEquals(409,response.statusCode());assertEquals(1,proxy.responses().get("STATUS_409"));assertEquals("TASK_OWNERSHIP_INVALID",proxy.errorCodes().get("STATUS"));assertFalse(proxy.errorCodes().toString().contains("private-diagnostic"));
        }finally{backend.stop(0);}
    }
    @Test void beforeGateDoesNotForwardAndAfterGateSeesExactlyOneCommittedResponse() throws Exception {
        for(var gate:new WorkerRestartProxy.Gate[]{WorkerRestartProxy.Gate.VERIFY_REQUEST,WorkerRestartProxy.Gate.FINALIZE_RESPONSE,WorkerRestartProxy.Gate.MULTIPART_COMPLETE_RESPONSE,WorkerRestartProxy.Gate.STATUS_RESPONSE}){
            AtomicInteger calls=new AtomicInteger();var backend=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            backend.createContext("/",exchange->{calls.incrementAndGet();exchange.sendResponseHeaders(200,2);exchange.getResponseBody().write("{}".getBytes());exchange.close();});backend.start();
            try(var proxy=new WorkerRestartProxy("http://127.0.0.1:"+backend.getAddress().getPort(),gate);var executor=Executors.newSingleThreadExecutor();var client=HttpClient.newHttpClient()){
                String path=gate==WorkerRestartProxy.Gate.VERIFY_REQUEST?"/verify":gate==WorkerRestartProxy.Gate.MULTIPART_COMPLETE_RESPONSE?"/result-transfers/multipart/owned/complete":gate==WorkerRestartProxy.Gate.STATUS_RESPONSE?"/status":"/finalize";
                var waiting=executor.submit(()->client.send(HttpRequest.newBuilder(URI.create(proxy.base()+path)).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding()));
                assertTrue(proxy.reached.await(3,TimeUnit.SECONDS));assertEquals(gate==WorkerRestartProxy.Gate.VERIFY_REQUEST?0:1,calls.get());
                var second=client.send(HttpRequest.newBuilder(URI.create(proxy.base()+path)).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());assertEquals(200,second.statusCode());
                if(gate==WorkerRestartProxy.Gate.MULTIPART_COMPLETE_RESPONSE)assertEquals(2,proxy.counts().get("MULTIPART_COMPLETE"));
                if(gate==WorkerRestartProxy.Gate.STATUS_RESPONSE){assertEquals(2,proxy.counts().get("STATUS"));assertEquals(2,proxy.responses().get("STATUS_200"));}
                proxy.release.countDown();assertThrows(Exception.class,()->waiting.get(3,TimeUnit.SECONDS));
            }finally{backend.stop(0);}
        }
    }
}
