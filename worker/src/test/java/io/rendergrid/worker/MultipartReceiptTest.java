package io.rendergrid.worker;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MultipartReceiptTest {
    @TempDir Path root;
    ResultJournal.Entry ready(ResultJournal journal)throws Exception{
        Path work=journal.createDirectory(1);var assigned=new AssignedTask(1,1,1,"fixture.blend","Scene",1,"CYCLES","CPU","s".repeat(43),"a".repeat(64),1);
        var entry=journal.prepare(assigned,7,work);Files.createDirectories(work.resolve("output"));Files.write(work.resolve("output/result.exr"),new byte[]{1,2,3});
        return journal.ready(entry,"EXR");
    }
    @Test void explicit_test_configuration_and_part_technical_bounds(){
        assertFalse(SubmissionConfiguration.fromEnvironment(Map.of()).multipartConfiguration().enabled());
        assertThrows(IllegalArgumentException.class,()->MultipartConfiguration.fromEnvironment(Map.of("WORKER_S3_MULTIPART_TEST_ENABLED","true"),true));
        assertThrows(IllegalArgumentException.class,()->MultipartConfiguration.fromEnvironment(Map.of("WORKER_S3_MULTIPART_TEST_ENABLED","true","WORKER_S3_MULTIPART_THRESHOLD_BYTES","1","WORKER_S3_MULTIPART_PART_BYTES","5242880"),false));
        assertThrows(IllegalArgumentException.class,()->new MultipartConfiguration(true,1,5242879));
        assertEquals(5242880,MultipartConfiguration.fromEnvironment(Map.of("WORKER_S3_MULTIPART_TEST_ENABLED","true","WORKER_S3_MULTIPART_THRESHOLD_BYTES","1","WORKER_S3_MULTIPART_PART_BYTES","5242880"),true).partBytes());
    }
    @Test void restart_preserves_fixed_plan_and_never_stores_secret_or_url()throws Exception{
        var journal=new ResultJournal(root);var entry=ready(journal);var store=new MultipartReceiptStore(journal);
        var prepared=MultipartReceipt.prepare(entry,journal.output(entry),S3TransferReceipt.Purpose.NORMAL,5242880);store.save(entry,prepared);
        var authorized=prepared.copy(prepared.purpose(),MultipartReceipt.Stage.AUTHORIZED,UUID.randomUUID(),"upload","b".repeat(64),prepared.parts(),null,null,false);store.save(entry,authorized);
        assertEquals(authorized,new MultipartReceiptStore(new ResultJournal(root)).load(entry,prepared.purpose()));
        Path file=journal.directory(entry).resolve("s3-multipart-NORMAL.json");var before=Files.readAllBytes(file);var time=Files.getLastModifiedTime(file);store.save(entry,authorized);
        assertArrayEquals(before,Files.readAllBytes(file));assertEquals(time,Files.getLastModifiedTime(file));
        String text=Files.readString(file);assertFalse(text.contains("s".repeat(43)));assertFalse(text.contains("uploadUrl"));assertFalse(text.contains("signature"));
    }
    @Test void held_and_corrupt_receipts_never_resume_or_overwrite()throws Exception{
        var journal=new ResultJournal(root);var entry=ready(journal);var store=new MultipartReceiptStore(journal);
        var prepared=MultipartReceipt.prepare(entry,journal.output(entry),S3TransferReceipt.Purpose.NORMAL,5242880);store.save(entry,prepared);MultipartSubmission.hold(entry,store,prepared);
        assertThrows(IOException.class,()->store.save(entry,prepared));
        Path file=journal.directory(entry).resolve("s3-multipart-NORMAL.json");Files.writeString(file,"{broken");
        assertThrows(IOException.class,()->store.load(entry,prepared.purpose()));assertEquals("{broken",Files.readString(file));
    }
    @Test void successful_part_etag_and_transfer_binding_cannot_change()throws Exception{
        var journal=new ResultJournal(root);var entry=ready(journal);var store=new MultipartReceiptStore(journal);
        var prepared=MultipartReceipt.prepare(entry,journal.output(entry),S3TransferReceipt.Purpose.NORMAL,5242880);store.save(entry,prepared);
        var authorized=prepared.copy(prepared.purpose(),MultipartReceipt.Stage.AUTHORIZED,UUID.randomUUID(),"upload","b".repeat(64),prepared.parts(),null,null,false);store.save(entry,authorized);
        var p=authorized.parts().getFirst();var parts=List.of(new MultipartReceipt.Part(1,0,p.size(),p.sha256(),"etag"));
        var uploaded=authorized.copy(authorized.purpose(),MultipartReceipt.Stage.UPLOADING,authorized.transferId(),authorized.uploadId(),authorized.targetFingerprint(),parts,null,null,false);store.save(entry,uploaded);
        var changed=List.of(new MultipartReceipt.Part(1,0,p.size(),p.sha256(),"other"));
        assertThrows(IOException.class,()->store.save(entry,uploaded.copy(uploaded.purpose(),uploaded.stage(),uploaded.transferId(),"other-upload",uploaded.targetFingerprint(),parts,null,null,false)));
        assertThrows(IOException.class,()->store.save(entry,uploaded.copy(uploaded.purpose(),uploaded.stage(),uploaded.transferId(),uploaded.uploadId(),uploaded.targetFingerprint(),changed,null,null,false)));
    }
    @Test void bounded_stream_does_not_send_adjacent_bytes()throws Exception{
        Path source=root.resolve("source");Files.write(source,new byte[]{0,1,2,3,4,5});
        try(var stream=WorkerApiClient.partStream(source,2,3)){assertArrayEquals(new byte[]{2,3,4},stream.readAllBytes());assertEquals(-1,stream.read());}
        assertThrows(IOException.class,()->WorkerApiClient.partStream(source,4,3));
    }
    @Test void failed_atomic_receipt_replace_preserves_prior_document()throws Exception{
        var journal=new ResultJournal(root);var entry=ready(journal);var store=new MultipartReceiptStore(journal);
        var prepared=MultipartReceipt.prepare(entry,journal.output(entry),S3TransferReceipt.Purpose.NORMAL,5242880);store.save(entry,prepared);
        Path file=journal.directory(entry).resolve("s3-multipart-NORMAL.json");byte[] previous=Files.readAllBytes(file);
        var failing=new MultipartReceiptStore(new ResultJournal(root,(source,target)->{throw new IOException("원자 교체 실패 대역");}));
        var authorized=prepared.copy(prepared.purpose(),MultipartReceipt.Stage.AUTHORIZED,UUID.randomUUID(),"upload","b".repeat(64),prepared.parts(),null,null,false);
        assertThrows(IOException.class,()->failing.save(entry,authorized));assertArrayEquals(previous,Files.readAllBytes(file));
    }
    @Test void modified_local_source_is_rejected_without_changing_receipt()throws Exception{
        var journal=new ResultJournal(root);var entry=ready(journal);var store=new MultipartReceiptStore(journal);
        var prepared=MultipartReceipt.prepare(entry,journal.output(entry),S3TransferReceipt.Purpose.NORMAL,5242880);store.save(entry,prepared);
        Path file=journal.directory(entry).resolve("s3-multipart-NORMAL.json");byte[] previous=Files.readAllBytes(file);Files.write(journal.output(entry),new byte[]{3,2,1});
        assertThrows(IOException.class,()->store.load(entry,prepared.purpose()));assertArrayEquals(previous,Files.readAllBytes(file));
    }
    @Test void checksum_headers_are_bound_and_urls_are_redacted()throws Exception{
        String sha="b".repeat(64);URI url=URI.create("http://127.0.0.1/owned?uploadId=upload&partNumber=1&signature=private");
        var valid=new WorkerApiClient.MultipartPartAuthorization(1,3,sha,url,Map.of("content-length",List.of("3"),"x-amz-checksum-sha256",List.of(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha)))),Instant.now().plusSeconds(30));
        WorkerApiClient.validatePartAuthorization(valid);assertFalse(valid.toString().contains("private"));
        assertEquals("upload",WorkerApiClient.queryValue(url,"uploadId"));
        var invalid=new WorkerApiClient.MultipartPartAuthorization(1,3,sha,url,Map.of("content-length",List.of("4")),Instant.now().plusSeconds(30));
        assertThrows(IOException.class,()->WorkerApiClient.validatePartAuthorization(invalid));
        assertThrows(IOException.class,()->WorkerApiClient.queryValue(URI.create("http://127.0.0.1/a?uploadId=a&uploadId=b"),"uploadId"));
    }
}
