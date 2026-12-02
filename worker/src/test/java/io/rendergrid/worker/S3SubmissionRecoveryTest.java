package io.rendergrid.worker;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class S3SubmissionRecoveryTest {
    @TempDir Path directory;
    final UUID transfer=UUID.randomUUID();final AtomicInteger puts=new AtomicInteger(),verifications=new AtomicInteger(),authorizations=new AtomicInteger();
    String decision="NORMAL";boolean failVerify,missingVersion,serverHeld,loseFinish;ResultJournal.Entry entry;HttpServer server;
    final JsonMapper mapper=JsonMapper.builder().build();
    ResultJournal.Entry ready(SubmissionRecovery recovery,String format) throws Exception {
        var journal=recovery.journal();Path work=journal.createDirectory(1);
        var task=new AssignedTask(1,1,1,"scene.blend","Scene",1,"CYCLES","CPU","s".repeat(43),"f".repeat(64),1);
        var prepared=journal.prepare(task,7,work);Files.createDirectories(work.resolve("output"));
        if(format.equals("PNG"))ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_ARGB),"png",work.resolve("output/result.png").toFile());
        else Files.write(work.resolve("output/result.exr"),OutputFormatFixture.exr(false));
        return journal.ready(prepared,format);
    }
    WorkerApiClient client() {return new WorkerApiClient(new WorkerConfiguration("test",URI.create("http://127.0.0.1:"+server.getAddress().getPort()),directory,"blender","internal-token",Duration.ofSeconds(10)));}
    SubmissionRecovery recovery(WorkerApiClient client,boolean enabled,int requests) throws Exception {
        return new SubmissionRecovery(directory,client,new SubmissionConfiguration(new SubmissionRetry.Policy(requests,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0),1024,enabled),delay->{});
    }
    void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            try {
                String path=exchange.getRequestURI().getPath();byte[] input=exchange.getRequestBody().readAllBytes();int status=200;Object body=Map.of();
                if(path.equals("/owned-object")){
                    assertNull(exchange.getRequestHeaders().getFirst("Authorization"));assertArrayEquals(Files.readAllBytes(directory.resolve("result-recovery").resolve(entry.directoryName()).resolve("output/result."+entry.fileFormat().toLowerCase())),input);
                    assertEquals(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(entry.sha256())),exchange.getRequestHeaders().getFirst("x-amz-checksum-sha256"));
                    puts.incrementAndGet();if(!missingVersion)exchange.getResponseHeaders().add("x-amz-version-id","exact-v");
                }else{
                    assertEquals("Bearer internal-token",exchange.getRequestHeaders().getFirst("Authorization"));
                    if(path.endsWith("/stopped"))status=204;
                    else if(path.endsWith("/check"))body=Map.of("status",decision);
                    else if(path.endsWith("/verify")){
                        verifications.incrementAndGet();assertEquals("exact-v",mapper.readTree(input).get("versionId").stringValue());
                        if(failVerify)status=503;else if(serverHeld)body=Map.of("transferId",transfer.toString(),"state","HELD","reason","HEAD_UNAVAILABLE");else body=Map.of("transferId",transfer.toString(),"state","VERIFIED","versionId","exact-v","reason","VERIFIED");
                    }else if(path.endsWith("/finalize") || path.endsWith("/adopt")){
                        if(path.endsWith("/adopt"))assertEquals("s".repeat(43),exchange.getRequestHeaders().getFirst("X-Recovery-Secret"));
                        else assertEquals("7",exchange.getRequestHeaders().getFirst("X-Worker-Id"));
                        body=Map.of("status",path.endsWith("/adopt")?"ACCEPTED":"COMPLETED");decision="ACCEPTED";if(loseFinish){loseFinish=false;status=503;}
                    }else if(path.endsWith("/result-transfers") || path.endsWith("/put-url")){
                        authorizations.incrementAndGet();assertEquals(decision.equals("UPLOAD")?"CANDIDATE":"NORMAL",mapper.readTree(input).get("purpose").stringValue());
                        body=Map.of("transferId",transfer.toString(),"mode","PUT","uploadUrl","http://127.0.0.1:"+server.getAddress().getPort()+"/owned-object?signature=fixture",
                                "requiredHeaders",Map.of("content-type",List.of(entry.fileFormat().equals("PNG")?"image/png":"image/x-exr"),"content-length",List.of(Long.toString(entry.fileSize())),"x-amz-checksum-sha256",List.of(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(entry.sha256())))),"expiresAt",Instant.now().plusSeconds(30).toString());
                    }else fail("기존 HTTP 결과 업로드로 전환하면 안 됩니다.");
                }
                byte[] response=mapper.writeValueAsBytes(body);exchange.sendResponseHeaders(status,status==204?-1:response.length);if(status!=204)exchange.getResponseBody().write(response);
            }catch(Exception failure){throw new RuntimeException(failure);}finally{exchange.close();}
        });server.start();
    }
    @ParameterizedTest @ValueSource(strings={"PNG","EXR"})
    void normalAndCandidateUseSharedValidationAndExactVersionWithoutCredentialToStorage(String format) throws Exception {
        for(String initial:List.of("NORMAL","UPLOAD")){
            decision=initial;start();
            try(var client=client()){
                var recovery=recovery(client,true,12);entry=ready(recovery,format);recovery.submit(entry,()->false);
                assertTrue(recovery.journal().entries().isEmpty());
            }finally{server.stop(0);}
        }
        assertEquals(2,puts.get());assertEquals(2,verifications.get());
    }
    @Test void restartAfterVerifyFailureUsesSavedVersionWithoutAnotherPut() throws Exception {
        failVerify=true;start();try(var client=client()){
            var recovery=recovery(client,true,5);entry=ready(recovery,"PNG");assertThrows(Exception.class,()->recovery.submit(entry,()->false));
            assertEquals(S3TransferReceipt.Stage.UPLOADED,new S3TransferReceiptStore(recovery.journal()).inspect(entry,S3TransferReceipt.Purpose.NORMAL).receipt().stage());
        }
        failVerify=false;try(var client=client()){
            var restarted=recovery(client,true,12);assertTrue(restarted.recover());assertTrue(restarted.journal().entries().isEmpty());
        }finally{server.stop(0);}
        assertEquals(1,puts.get());assertEquals(1,authorizations.get());
    }
    @Test void missingPutVersionIsHeldAndRestartDoesNotRepeatPutOrDiscardFile() throws Exception {
        missingVersion=true;start();try(var client=client()){
            var recovery=recovery(client,true,12);entry=ready(recovery,"PNG");assertThrows(Exception.class,()->recovery.submit(entry,()->false));
            var held=new S3TransferReceiptStore(recovery.journal()).inspect(entry,S3TransferReceipt.Purpose.NORMAL);assertTrue(held.held());assertEquals(S3TransferReceipt.Stage.PUT_STARTED,held.receipt().stage());
            assertFalse(recovery(client,true,12).recover());assertTrue(Files.isRegularFile(recovery.journal().output(entry)));
        }finally{server.stop(0);}
        assertEquals(1,puts.get());
    }
    @Test void lostFinishResponseKeepsReceiptAndAuthenticatedCheckFinishesAfterRestart() throws Exception {
        loseFinish=true;start();try(var client=client()){
            var recovery=recovery(client,true,6);entry=ready(recovery,"PNG");assertThrows(Exception.class,()->recovery.submit(entry,()->false));
            assertEquals(S3TransferReceipt.Stage.SERVER_VERIFIED,new S3TransferReceiptStore(recovery.journal()).inspect(entry,S3TransferReceipt.Purpose.NORMAL).receipt().stage());
        }
        try(var client=client()){var restarted=recovery(client,true,12);assertTrue(restarted.recover());assertTrue(restarted.journal().entries().isEmpty());}
        finally{server.stop(0);}assertEquals(1,puts.get());
    }
    @Test void serverHeldPreservesObservedUploadedVersionWithoutFinalization() throws Exception {
        serverHeld=true;start();try(var client=client()){
            var recovery=recovery(client,true,12);entry=ready(recovery,"PNG");assertThrows(Exception.class,()->recovery.submit(entry,()->false));
            var found=new S3TransferReceiptStore(recovery.journal()).inspect(entry,S3TransferReceipt.Purpose.NORMAL);
            assertTrue(found.held());assertEquals("exact-v",found.receipt().exactVersionId());assertEquals(S3TransferReceipt.Stage.UPLOADED,found.receipt().stage());assertTrue(Files.isRegularFile(recovery.journal().output(entry)));
        }finally{server.stop(0);}
    }
    @Test void disabledModeDoesNotFallBackToHttpWhenS3ReceiptExists() throws Exception {
        start();try(var client=client()){
            var recovery=recovery(client,false,12);entry=ready(recovery,"PNG");
            new S3TransferReceiptStore(recovery.journal()).save(entry,new S3TransferReceipt(transfer,S3TransferReceipt.Purpose.NORMAL,S3TransferReceipt.UploadMode.PUT,1,1,7,1,"f".repeat(64),"PNG",entry.fileSize(),entry.sha256(),S3TransferReceipt.Stage.AUTHORIZED,null,false));
            assertThrows(Exception.class,()->recovery.submit(entry,()->false));assertEquals(0,puts.get());assertEquals(0,authorizations.get());
        }finally{server.stop(0);}
    }
    @Test void enablingMultipartPreservesExistingPutReceiptRoute()throws Exception{
        start();try(var client=client()){
            var configured=new SubmissionConfiguration(new SubmissionRetry.Policy(12,Duration.ofSeconds(3),Duration.ofMillis(1),Duration.ofMillis(2),0),1024,true,new MultipartConfiguration(true,1,5242880));
            var recovery=new SubmissionRecovery(directory,client,configured,delay->{});entry=ready(recovery,"PNG");
            new S3TransferReceiptStore(recovery.journal()).save(entry,new S3TransferReceipt(transfer,S3TransferReceipt.Purpose.NORMAL,S3TransferReceipt.UploadMode.PUT,1,1,7,1,"f".repeat(64),"PNG",entry.fileSize(),entry.sha256(),S3TransferReceipt.Stage.AUTHORIZED,null,false));
            recovery.submit(entry,()->false);assertTrue(recovery.journal().entries().isEmpty());assertEquals(1,puts.get());
        }finally{server.stop(0);}
    }
}
