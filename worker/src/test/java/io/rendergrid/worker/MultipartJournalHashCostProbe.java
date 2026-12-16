package io.rendergrid.worker;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.mockito.Mockito;
import tools.jackson.databind.json.JsonMapper;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** 실제 제품 저널/receipt 메서드의 로컬 파일 비용만 측정한다. API 완료는 모의 증거다. */
public final class MultipartJournalHashCostProbe {
    static final long FILE_BYTES=13685571L;
    static final String SHA="b0fb44c6d4f7d1e948ace80b4a4e780ec5288ac68d32ee078cda7436e8ca547c";
    static final class Phase {
        final String name;final Instant started=Instant.now();final long begin=System.nanoTime();
        final JournalHashReadSensor.PhaseEvent marker=new JournalHashReadSensor.PhaseEvent();
        Instant ended;double elapsedMs,verifyMs;int saves,verifies,writes,verifyFailures;String failure;
        Phase(String name){this.name=name;marker.phase=name;marker.begin();}
        Map<String,Object> projection(){var result=new LinkedHashMap<String,Object>();result.put("phase",name);result.put("elapsedMs",elapsedMs);result.put("verifyInclusiveMs",verifyMs);
            result.put("saveCalls",saves);result.put("verifyCalls",verifies);result.put("receiptWriteCalls",writes);result.put("verifyFailures",verifyFailures);result.put("failureType",failure);return result;}
    }
    @FunctionalInterface interface Work<T>{T run()throws Exception;}
    final List<Phase> phases=new ArrayList<>();Phase active;long reservedLogicalReadBytes;
    void reserve(long bytes)throws IOException{reservedLogicalReadBytes=Math.addExact(reservedLogicalReadBytes,bytes);if(reservedLogicalReadBytes>32*FILE_BYTES)throw new IOException("사전 논리 읽기 예산을 넘었습니다.");}
    <T>T phase(String name,Work<T> work)throws Exception{
        Phase previous=active;Phase phase=new Phase(name);active=phase;phases.add(phase);
        try{return work.run();}catch(Exception failure){phase.failure=failure.getClass().getSimpleName();throw failure;}
        finally{phase.marker.end();phase.marker.commit();phase.ended=Instant.now();phase.elapsedMs=(System.nanoTime()-phase.begin)/1e6;active=previous;}
    }
    ResultJournal observedJournal(Path root)throws Exception{
        var journal=spy(new ResultJournal(root));
        doAnswer(call->{if(active!=null)active.verifies++;reserve(FILE_BYTES);long start=System.nanoTime();try{return call.callRealMethod();}
            catch(Throwable failure){if(active!=null)active.verifyFailures++;throw failure;}finally{if(active!=null)active.verifyMs+=(System.nanoTime()-start)/1e6;}}).when(journal).verify(any());
        doAnswer(call->{if(active!=null)active.writes++;return call.callRealMethod();}).when(journal).writeMultipartReceipt(any(),any(),any());return journal;
    }
    MultipartReceiptStore observedStore(ResultJournal journal)throws Exception{
        var store=spy(new MultipartReceiptStore(journal));doAnswer(call->{if(active!=null)active.saves++;return call.callRealMethod();}).when(store).save(any(),any());return store;
    }
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args[0]).toRealPath(),source=Path.of(args[1]).toRealPath();String run=args[2];
        if(!run.matches("[a-f0-9]{32}")||!Files.readString(root.resolve(".journal-hash-owned")).equals(run)||Files.isSymbolicLink(source)||Files.size(source)!=FILE_BYTES||!SHA.equals(hash(source)))throw new IllegalArgumentException("승인된 소유 입력 또는 실행 표식이 다릅니다.");
        var probe=new MultipartJournalHashCostProbe();var evidence=new LinkedHashMap<String,Object>();boolean failed=false;long cpu=((OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
        try{
            var journal=probe.observedJournal(root.resolve("worker"));Path directory=journal.createDirectory(1);var task=new AssignedTask(1,1,1,"fixture.blend","Scene",1,"CYCLES","CPU","s".repeat(43),"a".repeat(64),1);
            var preparing=journal.prepare(task,1,directory);Files.createDirectories(directory.resolve("output"));Path output=directory.resolve("output/result.exr");Files.copy(source,output);
            try(var sensor=new JournalHashReadSensor()){
                probe.reserve(FILE_BYTES);var entry=probe.phase("READY_WHOLE_HASH",()->journal.ready(preparing,"EXR"));
                var store=probe.observedStore(journal);
                probe.phase("ENTRY_VERIFY",()->{journal.verify(entry);return null;});
                probe.phase("LOCAL_FORMAT",()->{new LocalResultValidator().validate(output,"EXR");return null;});
                probe.phase("INITIAL_LOAD",()->store.load(entry,S3TransferReceipt.Purpose.NORMAL));
                probe.reserve(FILE_BYTES);var receipt=probe.phase("PREPARE_RANGE_HASH",()->MultipartReceipt.prepare(entry,output,S3TransferReceipt.Purpose.NORMAL,5242880));
                evidence.put("partManifest",receipt.parts());
                probe.save(store,entry,receipt,"SAVE_PREPARED");
                receipt=copy(receipt,MultipartReceipt.Stage.AUTHORIZED,UUID.fromString("00000000-0000-0000-0000-000000000001"),"fixture-upload","b".repeat(64),receipt.parts(),null,null);probe.save(store,entry,receipt,"SAVE_AUTHORIZED");
                receipt=copy(receipt,MultipartReceipt.Stage.UPLOADING,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),null,null);probe.save(store,entry,receipt,"SAVE_UPLOADING");
                for(int i=0;i<receipt.parts().size();i++){
                    int number=i+1;probe.phase("BEFORE_PART_"+number,()->{journal.verify(entry);return null;});
                    var old=receipt.parts().get(i);var progress=new ArrayList<>(receipt.parts());progress.set(i,new MultipartReceipt.Part(old.partNumber(),old.offset(),old.size(),old.sha256(),"fixture-etag-"+number));
                    receipt=copy(receipt,receipt.stage(),receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),progress,null,null);probe.save(store,entry,receipt,"SAVE_PART_"+number);
                }
                receipt=copy(receipt,MultipartReceipt.Stage.COMPLETE_STARTED,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),null,null);probe.save(store,entry,receipt,"SAVE_COMPLETE_STARTED");
                String composite=MultipartReceipt.expectedComposite(receipt.parts());receipt=copy(receipt,MultipartReceipt.Stage.SERVER_VERIFIED,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),"fixture-version",composite);probe.save(store,entry,receipt,"SAVE_SERVER_VERIFIED");
                var api=Mockito.mock(WorkerApiClient.class);var configuration=new MultipartConfiguration(true,1048576,5242880);
                MultipartReceipt recovered=probe.phase("RECOVERY_VERIFIED_SHORT_CIRCUIT",()->new MultipartSubmission(journal,api,configuration).transfer(entry,S3TransferReceipt.Purpose.NORMAL,()->{}));
                if(!receipt.equals(recovered))throw new IOException("검증된 모의 근거의 재진입이 달라졌습니다.");Mockito.verifyNoInteractions(api);
                receipt=copy(receipt,MultipartReceipt.Stage.FINISH_STARTED,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),receipt.exactVersionId(),receipt.composite());probe.save(store,entry,receipt,"SAVE_FINISH_STARTED");
                receipt=copy(receipt,MultipartReceipt.Stage.FINAL_ACKNOWLEDGED,receipt.transferId(),receipt.uploadId(),receipt.targetFingerprint(),receipt.parts(),receipt.exactVersionId(),receipt.composite());probe.save(store,entry,receipt,"SAVE_FINAL_ACKNOWLEDGED");
                Path receiptFile=directory.resolve("s3-multipart-NORMAL.json");byte[] before=Files.readAllBytes(receiptFile);var time=Files.getLastModifiedTime(receiptFile);
                probe.save(store,entry,receipt,"SAVE_DUPLICATE_ACK");if(!Arrays.equals(before,Files.readAllBytes(receiptFile))||!time.equals(Files.getLastModifiedTime(receiptFile)))throw new IOException("멱등 저장이 문서를 변경했습니다.");
                probe.phase("FINAL_LOAD",()->store.load(entry,S3TransferReceipt.Purpose.NORMAL));
                evidence.put("fileReadRows",sensor.finish(root.resolve("private-file-reads.jfr"),output,probe.phases));
                evidence.put("localWholeSha256",entry.sha256());evidence.put("duplicateReceiptBytesAndMtimeUnchanged",true);evidence.put("localSourceRetained",Files.isRegularFile(output));
            }
            if(!SHA.equals(hash(source)))throw new IOException("읽기 전용 원본이 달라졌습니다.");evidence.put("sourceShaBeforeAfter",SHA);evidence.put("outcome","PASS");
        }catch(Exception failure){failed=true;evidence.put("outcome","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());}
        finally{
            evidence.put("phases",probe.phases.stream().map(Phase::projection).toList());evidence.put("reservedLogicalReadBytes",probe.reservedLogicalReadBytes);evidence.put("fileBytes",FILE_BYTES);evidence.put("runId",run);
            evidence.put("processCpuSecondsAtEndMinusBeforeSetup",(((OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime()-cpu)/1e9);
            evidence.put("fileOpenCount",null);evidence.put("fileOpenStatus","NO_SENSOR");evidence.put("networkRequests",0);evidence.put("realStorageProof",false);evidence.put("workerApplication",false);
            Files.writeString(root.resolve("probe-evidence.json"),JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(evidence));
        }
        if(failed)System.exit(1);
    }
    void save(MultipartReceiptStore store,ResultJournal.Entry entry,MultipartReceipt receipt,String phase)throws Exception{phase(phase,()->{store.save(entry,receipt);return null;});}
    static MultipartReceipt copy(MultipartReceipt old,MultipartReceipt.Stage stage,UUID id,String upload,String target,List<MultipartReceipt.Part> parts,String version,String composite){return old.copy(old.purpose(),stage,id,upload,target,parts,version,composite,false);}
    static String hash(Path file)throws Exception{MessageDigest digest=MessageDigest.getInstance("SHA-256");try(var stream=Files.newInputStream(file)){byte[] bytes=new byte[65536];for(int n;(n=stream.read(bytes))!=-1;)digest.update(bytes,0,n);}return HexFormat.of().formatHex(digest.digest());}
}
