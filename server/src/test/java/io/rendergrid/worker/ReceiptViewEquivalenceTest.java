package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** B는 행동 권한이 없는 TEST 모델이다. 제품 load/save/검증 호출부는 바꾸지 않는다. */
class ReceiptViewEquivalenceTest {
    private static final Map<String,Object> OBSERVATIONS=new LinkedHashMap<>();
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final byte[] ORIGINAL={1,2,3},CHANGED={3,2,1};
    @TempDir Path root;
    record Fixture(ResultJournal journal,MultipartReceiptStore store,ResultJournal.Entry entry,Path output,Path receipt,AtomicInteger verifies){}
    @FunctionalInterface interface Hook{void run()throws Exception;}
    Fixture fixture(String name)throws Exception{
        var journal=spy(new ResultJournal(root.resolve(name)));var verifies=new AtomicInteger();
        doAnswer(call->{verifies.incrementAndGet();return call.callRealMethod();}).when(journal).verify(any());
        Path directory=journal.createDirectory(1);var task=new AssignedTask(1,1,1,"fixture.blend","Scene",1,"CYCLES","CPU","s".repeat(43),"a".repeat(64),1);
        var preparing=journal.prepare(task,1,directory);Files.createDirectories(directory.resolve("output"));Path output=directory.resolve("output/result.exr");Files.write(output,ORIGINAL);
        var entry=journal.ready(preparing,"EXR");var store=new MultipartReceiptStore(journal);store.save(entry,MultipartReceipt.prepare(entry,output,S3TransferReceipt.Purpose.NORMAL,5242880));verifies.set(0);
        return new Fixture(journal,store,entry,output,directory.resolve("s3-multipart-NORMAL.json"),verifies);
    }
    /** 구조만 읽은 값은 payload 검증 증거가 아니며 이 메서드는 제품에 추가하지 않는다. */
    MultipartReceipt unvalidatedView(Fixture fixture)throws IOException{
        try{var found=JSON.readValue(fixture.receipt().toFile(),MultipartReceipt.class);if(found.purpose()!=S3TransferReceipt.Purpose.NORMAL||!found.matches(fixture.entry()))throw new IOException("모델 조회의 결합이 다릅니다.");return found;}
        catch(RuntimeException failure){throw new IOException("모델 조회 문서가 유효하지 않습니다.",failure);}
    }
    List<String> model(Fixture fixture,boolean pureView,Hook between)throws Exception{
        var trace=new ArrayList<String>();IOException rejected=null;
        try{if(pureView)unvalidatedView(fixture);else fixture.store().load(fixture.entry(),S3TransferReceipt.Purpose.NORMAL);trace.add("QUERY_RETURNED");}
        catch(IOException failure){rejected=failure;}
        finally{between.run();}
        if(rejected!=null){trace.add("DENIED");return trace;}
        try{fixture.journal().verify(fixture.entry());trace.add("BEHAVIOR_VERIFY_PASSED");trace.add("MODELED_AUTHORIZE");}
        catch(IOException failure){trace.add("DENIED");}
        return trace;
    }
    void changeSameSizeAndMtime(Fixture fixture,byte[] bytes,FileTime time)throws Exception{Files.write(fixture.output(),bytes);Files.setLastModifiedTime(fixture.output(),time);assertEquals(3,Files.size(fixture.output()));assertEquals(time,Files.getLastModifiedTime(fixture.output()));}
    @Test void unchanged_source_matches_actions_but_only_model_has_one_less_verify()throws Exception{
        var a=fixture("a");var b=fixture("b");byte[] beforeA=Files.readAllBytes(a.receipt()),beforeB=Files.readAllBytes(b.receipt());
        var traceA=model(a,false,()->{});var traceB=model(b,true,()->{});
        OBSERVATIONS.put("unchanged",Map.of("aTrace",traceA,"bTrace",traceB,"aVerifyCalls",a.verifies().get(),"bVerifyCalls",b.verifies().get(),"conditionalModelS",1));
        assertEquals(traceA,traceB);assertEquals(2,a.verifies().get());assertEquals(1,b.verifies().get());assertArrayEquals(beforeA,Files.readAllBytes(a.receipt()));assertArrayEquals(beforeB,Files.readAllBytes(b.receipt()));
    }
    @Test void transient_mutation_restore_is_expected_counterexample_not_equivalence()throws Exception{
        var a=fixture("a");var b=fixture("b");var timeA=Files.getLastModifiedTime(a.output());var timeB=Files.getLastModifiedTime(b.output());byte[] receiptA=Files.readAllBytes(a.receipt()),receiptB=Files.readAllBytes(b.receipt());
        changeSameSizeAndMtime(a,CHANGED,timeA);changeSameSizeAndMtime(b,CHANGED,timeB);
        var traceA=model(a,false,()->changeSameSizeAndMtime(a,ORIGINAL,timeA));var traceB=model(b,true,()->changeSameSizeAndMtime(b,ORIGINAL,timeB));
        OBSERVATIONS.put("transientRestored",Map.of("aTrace",traceA,"bTrace",traceB,"aVerifyCalls",a.verifies().get(),"bVerifyCalls",b.verifies().get(),"expectedCounterexample",true));
        assertEquals(List.of("DENIED"),traceA);assertEquals(List.of("QUERY_RETURNED","BEHAVIOR_VERIFY_PASSED","MODELED_AUTHORIZE"),traceB);assertNotEquals(traceA,traceB);
        assertArrayEquals(ORIGINAL,Files.readAllBytes(a.output()));assertArrayEquals(ORIGINAL,Files.readAllBytes(b.output()));assertArrayEquals(receiptA,Files.readAllBytes(a.receipt()));assertArrayEquals(receiptB,Files.readAllBytes(b.receipt()));
    }
    List<String> replaceAfterQuery(Fixture fixture,boolean pureView)throws Exception{
        var queryDone=new CountDownLatch(1);var writerDone=new CountDownLatch(1);
        try(var pool=Executors.newSingleThreadExecutor()){
            var future=pool.submit(()->model(fixture,pureView,()->{queryDone.countDown();if(!writerDone.await(5,TimeUnit.SECONDS))throw new IOException("모델 writer gate가 해제되지 않았습니다.");}));
            try{assertTrue(queryDone.await(5,TimeUnit.SECONDS));Path replacement=Files.createTempFile(root,"owned-replacement-",".bin");Files.write(replacement,CHANGED);Files.move(replacement,fixture.output(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            finally{writerDone.countDown();}
            return future.get(5,TimeUnit.SECONDS);
        }
    }
    @Test void replacement_before_behavior_is_denied_by_real_verify_in_both_models()throws Exception{
        var a=fixture("a");var b=fixture("b");byte[] receiptA=Files.readAllBytes(a.receipt()),receiptB=Files.readAllBytes(b.receipt());
        var traceA=replaceAfterQuery(a,false);var traceB=replaceAfterQuery(b,true);
        OBSERVATIONS.put("replaceBeforeBehavior",Map.of("aTrace",traceA,"bTrace",traceB,"aVerifyCalls",a.verifies().get(),"bVerifyCalls",b.verifies().get()));
        assertEquals(List.of("QUERY_RETURNED","DENIED"),traceA);assertEquals(traceA,traceB);assertArrayEquals(CHANGED,Files.readAllBytes(a.output()));assertArrayEquals(CHANGED,Files.readAllBytes(b.output()));assertArrayEquals(receiptA,Files.readAllBytes(a.receipt()));assertArrayEquals(receiptB,Files.readAllBytes(b.receipt()));
    }
    @Test void malformed_receipt_is_preserved_and_does_not_authorize_either_model()throws Exception{
        var a=fixture("a");var b=fixture("b");Files.writeString(a.receipt(),"{partial");Files.writeString(b.receipt(),"{partial");
        var traceA=model(a,false,()->{});var traceB=model(b,true,()->{});
        OBSERVATIONS.put("partialReceipt",Map.of("aTrace",traceA,"bTrace",traceB,"aVerifyCalls",a.verifies().get(),"bVerifyCalls",b.verifies().get()));
        assertEquals(List.of("DENIED"),traceA);assertEquals(traceA,traceB);assertEquals("{partial",Files.readString(a.receipt()));assertEquals("{partial",Files.readString(b.receipt()));
    }
    @Test void real_duplicate_ack_still_verifies_and_rejects_changed_source()throws Exception{
        var fixture=fixture("ack");var receipt=fixture.store().load(fixture.entry(),S3TransferReceipt.Purpose.NORMAL);UUID id=UUID.fromString("00000000-0000-0000-0000-000000000001");
        receipt=receipt.copy(receipt.purpose(),MultipartReceipt.Stage.AUTHORIZED,id,"fixture-upload","b".repeat(64),receipt.parts(),null,null,false);fixture.store().save(fixture.entry(),receipt);
        var part=receipt.parts().getFirst();var parts=List.of(new MultipartReceipt.Part(1,0,part.size(),part.sha256(),"fixture-etag"));
        receipt=receipt.copy(receipt.purpose(),MultipartReceipt.Stage.UPLOADING,id,receipt.uploadId(),receipt.targetFingerprint(),parts,null,null,false);fixture.store().save(fixture.entry(),receipt);
        receipt=receipt.copy(receipt.purpose(),MultipartReceipt.Stage.COMPLETE_STARTED,id,receipt.uploadId(),receipt.targetFingerprint(),parts,null,null,false);fixture.store().save(fixture.entry(),receipt);
        for(var stage:List.of(MultipartReceipt.Stage.SERVER_VERIFIED,MultipartReceipt.Stage.FINISH_STARTED,MultipartReceipt.Stage.FINAL_ACKNOWLEDGED)){
            receipt=receipt.copy(receipt.purpose(),stage,id,receipt.uploadId(),receipt.targetFingerprint(),parts,"fixture-version",MultipartReceipt.expectedComposite(parts),false);fixture.store().save(fixture.entry(),receipt);
        }
        byte[] before=Files.readAllBytes(fixture.receipt());var time=Files.getLastModifiedTime(fixture.receipt());fixture.verifies().set(0);
        new MultipartReceiptStore(fixture.journal()).save(fixture.entry(),receipt);int unchangedVerify=fixture.verifies().get();boolean unchanged=Arrays.equals(before,Files.readAllBytes(fixture.receipt()))&&time.equals(Files.getLastModifiedTime(fixture.receipt()));
        changeSameSizeAndMtime(fixture,CHANGED,Files.getLastModifiedTime(fixture.output()));fixture.verifies().set(0);MultipartReceipt exact=receipt;
        boolean denied=false;try{new MultipartReceiptStore(fixture.journal()).save(fixture.entry(),exact);}catch(IOException expected){denied=true;}
        OBSERVATIONS.put("duplicateAck",Map.of("unchangedVerifyCalls",unchangedVerify,"changedVerifyCalls",fixture.verifies().get(),"receiptBytesMtimeUnchanged",unchanged,"changedSourceDenied",denied));
        assertEquals(1,unchangedVerify);assertTrue(unchanged);assertTrue(denied);assertEquals(1,fixture.verifies().get());assertArrayEquals(before,Files.readAllBytes(fixture.receipt()));assertEquals(time,Files.getLastModifiedTime(fixture.receipt()));assertTrue(Files.isRegularFile(fixture.output()));
    }
    @AfterAll static void evidence()throws Exception{
        String configured=System.getenv("TEST_RECEIPT_VIEW_RUN_ROOT");if(configured==null)return;Path owned=Path.of(configured).toRealPath();String run=Files.readString(owned.resolve(".receipt-view-owned"));
        if(!run.matches("[a-f0-9]{32}")||!owned.getFileName().toString().equals("receipt-view-"+run))throw new IOException("모델 원장 소유권이 다릅니다.");
        Files.writeString(owned.resolve("model-evidence.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("fixtureBytes",3,"networkRequests",0,"productChanges",0,"observations",OBSERVATIONS)));
    }
}
