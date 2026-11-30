package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class S3TransferReceiptStoreTest {
    @TempDir Path directory;
    ResultJournal journal;
    ResultJournal.Entry entry;
    S3TransferReceiptStore store;
    UUID id=UUID.randomUUID();
    @BeforeEach void setup() throws Exception {
        journal=new ResultJournal(directory);Path work=journal.createDirectory(1);
        var task=new AssignedTask(1,1,1,"scene.blend","Scene",1,"CYCLES","CPU","s".repeat(43),"f".repeat(64),1);
        entry=journal.prepare(task,7,work);Files.createDirectories(work.resolve("output"));
        Files.write(work.resolve("output/result.png"),new byte[]{1,2,3});entry=journal.ready(entry,"PNG");store=new S3TransferReceiptStore(journal);
    }
    S3TransferReceipt receipt(S3TransferReceipt.Stage stage,String version,boolean held) {
        return new S3TransferReceipt(id,S3TransferReceipt.Purpose.NORMAL,S3TransferReceipt.UploadMode.PUT,1,1,7,1,"f".repeat(64),"PNG",3,entry.sha256(),stage,version,held);
    }
    Path file() throws IOException {return journal.directory(entry).resolve("s3-transfer-NORMAL.json");}
    @Test void oldJournalRemainsReadableAndMissingReceiptIsHeldWithoutWrites() throws Exception {
        byte[] before=Files.readAllBytes(journal.directory(entry).resolve("submission.json"));
        assertEquals("MISSING",store.inspect(entry,S3TransferReceipt.Purpose.NORMAL).reason());
        assertEquals(entry,new ResultJournal(directory).entries().getFirst());
        assertArrayEquals(before,Files.readAllBytes(journal.directory(entry).resolve("submission.json")));assertFalse(Files.exists(file()));
    }
    @Test void freshStoreReadsDurableExactVersionAndIdenticalSaveIsNoOp() throws Exception {
        store.save(entry,receipt(S3TransferReceipt.Stage.AUTHORIZED,null,false));
        store.save(entry,receipt(S3TransferReceipt.Stage.PUT_STARTED,null,false));
        var uploaded=receipt(S3TransferReceipt.Stage.UPLOADED,"exact-v",false);store.save(entry,uploaded);
        byte[] before=Files.readAllBytes(file());var time=Files.getLastModifiedTime(file());store.save(entry,uploaded);
        assertArrayEquals(before,Files.readAllBytes(file()));assertEquals(time,Files.getLastModifiedTime(file()));
        var found=new S3TransferReceiptStore(new ResultJournal(directory)).inspect(entry,S3TransferReceipt.Purpose.NORMAL);
        assertFalse(found.held());assertEquals(uploaded,found.receipt());
        String document=Files.readString(file());assertFalse(document.contains("recoverySecret"));assertFalse(document.contains("uploadUrl"));
    }
    @Test void corruptReceiptIsHeldAndNeverReplacedOrDeleted() throws Exception {
        Files.writeString(file(),"{broken");var inspection=store.inspect(entry,S3TransferReceipt.Purpose.NORMAL);
        assertTrue(inspection.held());assertNotNull(inspection.cause());
        assertThrows(IOException.class,()->store.save(entry,receipt(S3TransferReceipt.Stage.AUTHORIZED,null,false)));
        assertEquals("{broken",Files.readString(file()));assertTrue(Files.exists(journal.output(entry)));
    }
    @Test void differentBindingsAreHeldWithoutChangingPriorEvidence() throws Exception {
        store.save(entry,receipt(S3TransferReceipt.Stage.AUTHORIZED,null,false));String original=Files.readString(file());
        for(String field:new String[]{"taskId","attemptId","workerId","executionRound","inputFingerprint","fileFormat","fileSize","wholeSha256"}){
            String altered=switch(field){
                case "taskId","attemptId"->original.replace("\""+field+"\":1","\""+field+"\":2");
                case "workerId"->original.replace("\"workerId\":7","\"workerId\":8");
                case "executionRound"->original.replace("\"executionRound\":1","\"executionRound\":2");
                case "inputFingerprint"->original.replace("f".repeat(64),"a".repeat(64));
                case "fileFormat"->original.replace("PNG","EXR");
                case "fileSize"->original.replace("\"fileSize\":3","\"fileSize\":4");
                default->original.replace(entry.sha256(),"a".repeat(64));};
            assertNotEquals(original,altered);Files.writeString(file(),altered);
            assertEquals("BINDING_MISMATCH",store.inspect(entry,S3TransferReceipt.Purpose.NORMAL).reason());assertEquals(altered,Files.readString(file()));
        }
    }
    @Test void candidateReceiptDoesNotOverwriteNormalHistory() throws Exception {
        var normal=receipt(S3TransferReceipt.Stage.AUTHORIZED,null,false);store.save(entry,normal);
        var candidate=new S3TransferReceipt(UUID.randomUUID(),S3TransferReceipt.Purpose.CANDIDATE,S3TransferReceipt.UploadMode.PUT,1,1,7,1,"f".repeat(64),"PNG",3,entry.sha256(),S3TransferReceipt.Stage.AUTHORIZED,null,false);
        store.save(entry,candidate);assertEquals(normal,store.inspect(entry,S3TransferReceipt.Purpose.NORMAL).receipt());
        assertEquals(candidate,store.inspect(entry,S3TransferReceipt.Purpose.CANDIDATE).receipt());
    }
    @Test void heldVersionAndIdentityCannotBeChangedOrAutomaticallyResumed() throws Exception {
        store.save(entry,receipt(S3TransferReceipt.Stage.AUTHORIZED,null,false));store.save(entry,receipt(S3TransferReceipt.Stage.PUT_STARTED,null,false));store.save(entry,receipt(S3TransferReceipt.Stage.UPLOADED,"v",false));
        store.save(entry,receipt(S3TransferReceipt.Stage.UPLOADED,"v",true));byte[] before=Files.readAllBytes(file());
        assertThrows(IOException.class,()->store.save(entry,receipt(S3TransferReceipt.Stage.SERVER_VERIFIED,"v",false)));
        assertThrows(IOException.class,()->store.save(entry,receipt(S3TransferReceipt.Stage.UPLOADED,"other",true)));
        assertArrayEquals(before,Files.readAllBytes(file()));assertTrue(store.inspect(entry,S3TransferReceipt.Purpose.NORMAL).held());
    }
    @Test void stagesAdvanceOnlyWithSameVersionAndDifferentTransferCannotReplaceHistory() throws Exception {
        store.save(entry,receipt(S3TransferReceipt.Stage.AUTHORIZED,null,false));
        store.save(entry,receipt(S3TransferReceipt.Stage.PUT_STARTED,null,false));
        for(var stage:new S3TransferReceipt.Stage[]{S3TransferReceipt.Stage.UPLOADED,S3TransferReceipt.Stage.SERVER_VERIFIED,S3TransferReceipt.Stage.FINAL_ACKNOWLEDGED}) store.save(entry,receipt(stage,"v",false));
        byte[] before=Files.readAllBytes(file());
        assertThrows(IOException.class,()->store.save(entry,receipt(S3TransferReceipt.Stage.UPLOADED,"v",false)));
        var other=new S3TransferReceipt(UUID.randomUUID(),S3TransferReceipt.Purpose.NORMAL,S3TransferReceipt.UploadMode.PUT,1,1,7,1,"f".repeat(64),"PNG",3,entry.sha256(),S3TransferReceipt.Stage.AUTHORIZED,null,false);
        assertThrows(IOException.class,()->store.save(entry,other));assertArrayEquals(before,Files.readAllBytes(file()));
    }
    @Test void atomicMoveFailureKeepsPriorReceiptAndOriginalError() throws Exception {
        var original=receipt(S3TransferReceipt.Stage.AUTHORIZED,null,false);store.save(entry,original);store.save(entry,receipt(S3TransferReceipt.Stage.PUT_STARTED,null,false));byte[] before=Files.readAllBytes(file());
        IOException failure=new IOException("검증용 원자적 이동 실패");
        var failingJournal=new ResultJournal(directory,(source,target)->{throw failure;});
        assertSame(failure,assertThrows(IOException.class,()->new S3TransferReceiptStore(failingJournal).save(entry,receipt(S3TransferReceipt.Stage.UPLOADED,"v",false))));
        assertArrayEquals(before,Files.readAllBytes(file()));
        try(var files=Files.list(journal.directory(entry))){assertFalse(files.anyMatch(path->path.getFileName().toString().endsWith(".tmp")));}
    }
    @Test void unpublishedPartialFilesDoNotReplaceLastDurableSubmissionAndPutStartedReceipt() throws Exception {
        store.save(entry,receipt(S3TransferReceipt.Stage.AUTHORIZED,null,false));store.save(entry,receipt(S3TransferReceipt.Stage.PUT_STARTED,null,false));
        Files.writeString(journal.directory(entry).resolve("submission-partial.tmp"),"{partial");
        var restarted=new ResultJournal(directory);assertEquals(entry,restarted.entries().getFirst());
        assertEquals(S3TransferReceipt.Stage.PUT_STARTED,new S3TransferReceiptStore(restarted).inspect(entry,S3TransferReceipt.Purpose.NORMAL).receipt().stage());
        assertTrue(Files.isRegularFile(journal.output(entry)));assertTrue(Files.exists(journal.directory(entry).resolve("submission-partial.tmp")));
    }
    @Test void changedLocalResultIsHeldAndInvalidVersionOrStageCannotBePublished() throws Exception {
        assertThrows(IllegalArgumentException.class,()->receipt(S3TransferReceipt.Stage.UPLOADED,null,false));
        assertThrows(IllegalArgumentException.class,()->receipt(S3TransferReceipt.Stage.UPLOADED,"null",false));
        assertThrows(IOException.class,()->store.save(entry,receipt(S3TransferReceipt.Stage.SERVER_VERIFIED,"v",false)));
        Files.write(journal.output(entry),new byte[]{9});assertEquals("LOCAL_RESULT_MISMATCH",store.inspect(entry,S3TransferReceipt.Purpose.NORMAL).reason());assertTrue(Files.exists(journal.output(entry)));
    }
}
