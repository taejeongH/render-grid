package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class JournalHashReadSensorTest {
    @TempDir Path root;
    ResultJournal.Entry ready(ResultJournal journal)throws Exception{
        Path directory=journal.createDirectory(1);var task=new AssignedTask(1,1,1,"fixture.blend","Scene",1,"CYCLES","CPU","s".repeat(43),"a".repeat(64),1);
        var preparing=journal.prepare(task,1,directory);Files.createDirectories(directory.resolve("output"));Files.write(directory.resolve("output/result.exr"),new byte[]{1,2,3});return journal.ready(preparing,"EXR");
    }
    @Test void real_spy_and_jfr_measure_product_hash_not_expected_file_size()throws Exception{
        var probe=new MultipartJournalHashCostProbe();var journal=probe.observedJournal(root);var entry=ready(journal);
        try(var sensor=new JournalHashReadSensor()){
            probe.phase("VERIFY",()->{journal.verify(entry);return null;});
            var rows=sensor.finish(root.resolve("private.jfr"),journal.output(entry),probe.phases);
            String diagnosticRoot=System.getenv("TEST_JFR_SENSOR_DIAGNOSTIC_ROOT");
            if(diagnosticRoot!=null){
                Path owned=Path.of(diagnosticRoot).toRealPath();String run=Files.readString(owned.resolve(".sensor-diagnostic-owned"));
                if(!run.matches("[a-f0-9]{32}")||!owned.getFileName().toString().equals("jfr-diagnostic-"+run))throw new IOException("센서 진단 소유 루트가 다릅니다.");
                Files.copy(root.resolve("private.jfr"),owned.resolve("private-file-reads.jfr"));
                Files.writeString(owned.resolve("filter-diagnostics.json"),JsonMapper.builder().build().writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("unitFileBytes",3,"verifyCalls",probe.phases.getFirst().verifies,"filters",sensor.diagnostics(),"rows",rows)));
            }
            var measured=rows.stream().filter(row->row.get("scope").equals("JOURNAL_HASH")).findFirst().orElseThrow();
            assertEquals(3L,measured.get("readBytes"));assertEquals(1,probe.phases.getFirst().verifies);
            assertTrue(((Long)measured.get("fileReadEvents"))>0);assertEquals(1L,measured.get("endOfFileEvents"));
        }
    }
    @Test void replacement_before_real_verify_fails_and_preserves_prior_receipt()throws Exception{
        var journal=spy(new ResultJournal(root));var entry=ready(journal);var store=new MultipartReceiptStore(journal);
        var prepared=MultipartReceipt.prepare(entry,journal.output(entry),S3TransferReceipt.Purpose.NORMAL,5242880);store.save(entry,prepared);
        Path receipt=journal.directory(entry).resolve("s3-multipart-NORMAL.json");byte[] before=Files.readAllBytes(receipt);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        doAnswer(call->{entered.countDown();if(!release.await(5,TimeUnit.SECONDS))throw new IOException("단위 검증 gate가 해제되지 않았습니다.");return call.callRealMethod();}).when(journal).verify(any());
        var authorized=prepared.copy(prepared.purpose(),MultipartReceipt.Stage.AUTHORIZED,UUID.randomUUID(),"fixture-upload","b".repeat(64),prepared.parts(),null,null,false);
        try(var pool=Executors.newSingleThreadExecutor()){
            var future=pool.submit(()->{assertThrows(IOException.class,()->store.save(entry,authorized));});
            try{assertTrue(entered.await(5,TimeUnit.SECONDS));Path changed=root.resolve("replacement");Files.write(changed,new byte[]{3,2,1});Files.move(changed,journal.output(entry),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            finally{release.countDown();}
            future.get(5,TimeUnit.SECONDS);
        }
        assertArrayEquals(before,Files.readAllBytes(receipt));
    }
}
