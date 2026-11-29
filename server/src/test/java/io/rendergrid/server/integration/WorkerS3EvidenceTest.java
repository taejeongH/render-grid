package io.rendergrid.server.integration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class WorkerS3EvidenceTest {
    @TempDir Path root;
    @Test void evidenceStaysInExplicitOwnedRootAndAfterCallerCleanup() throws Exception {
        Path application=WorkerS3Evidence.applicationRoot(root.toString());Path file=Files.writeString(application.resolve("private.log"),"기록");
        assertEquals(root.toRealPath(),application.getParent().toRealPath());assertTrue(Files.exists(file));
    }
    @Test void publicProjectionExcludesSecretPathAndArbitraryLogText() throws Exception {
        var projected=WorkerS3Evidence.attempts(List.of(Map.of("id",1,"status","FAILED","failure_reason","PROJECT_PREPARATION_FAILED","recovery_secret","private-value","error_message","private-path")));
        assertEquals(3,projected.getFirst().size());assertFalse(projected.toString().contains("private"));
        Path log=Files.writeString(root.resolve("private.log"),"secret=private-value URL=private-url HTTP 상태: 413");
        assertEquals(List.of(413),WorkerS3Evidence.httpStatuses(log));
    }
    @Test void mixedEncodingLogKeepsAsciiHttpStatusAndRawFileUnchanged() throws Exception {
        Path log=root.resolve("mixed.log");byte[] original=new byte[]{(byte)0xff,32,72,84,84,80,32,(byte)0xec,(byte)0x83,(byte)0x81,(byte)0xed,(byte)0x83,(byte)0x9c,58,32,52,49,51};
        Files.write(log,original);assertEquals(List.of(413),WorkerS3Evidence.httpStatuses(log));assertArrayEquals(original,Files.readAllBytes(log));
        byte[] windowsKorean=new byte[]{72,84,84,80,32,(byte)0xbb,(byte)0xf3,(byte)0xc5,(byte)0xc2,58,32,52,49,51};
        Files.write(log,windowsKorean);assertEquals(List.of(413),WorkerS3Evidence.httpStatuses(log));assertArrayEquals(windowsKorean,Files.readAllBytes(log));
    }
    @Test void receiptProjectionNeverExportsRawJournalOrCredential() throws Exception {
        Path directory=Files.createDirectories(root.resolve("result-recovery/owned"));
        Files.writeString(directory.resolve("submission.json"),"{\"secret\":\"private-value\"}");
        Files.writeString(directory.resolve("s3-transfer-NORMAL.json"),"{\"stage\":\"PUT_STARTED\",\"held\":true,\"uploadUrl\":\"private-url\"}");
        var receipt=WorkerS3Evidence.receiptStages(root);assertEquals(1,receipt.size());assertFalse(receipt.toString().contains("private"));assertEquals("PUT_STARTED",receipt.getFirst().get("stage"));
    }
}
