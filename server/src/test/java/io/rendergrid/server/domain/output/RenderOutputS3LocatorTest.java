package io.rendergrid.server.domain.output;

import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RenderOutputS3LocatorTest {
    private final Instant now = Instant.parse("2026-11-28T00:00:00Z");
    private ResultTransfer transfer() {
        var transfer = new ResultTransfer(UUID.randomUUID(), 1, 2, 1, "b".repeat(64),
                ResultTransfer.Purpose.NORMAL, "bucket", "key", 68, "PNG", "a".repeat(64), now);
        transfer.recordPutAuthorization("c".repeat(64), now.plusSeconds(60), now);
        return transfer;
    }
    private String checksum() { return Base64.getEncoder().encodeToString(HexFormat.of().parseHex("a".repeat(64))); }
    @Test void preservesExactLocatorAndMissingTypeProofWithoutDiskPath() {
        var transfer = transfer(); transfer.recordAuthorizedPutVerification("exact-version", checksum(), now);
        var output = RenderOutput.verifiedS3(transfer, now);
        assertEquals(ResultStorageBackend.S3, output.getStorageBackend()); assertNull(output.getStoragePath());
        assertEquals("bucket", output.locator().bucket()); assertEquals("key", output.locator().objectKey());
        assertEquals("exact-version", output.locator().versionId()); assertEquals(transfer.getId(), output.getResultTransferId());
        assertEquals(transfer.getAttemptId(), output.getAttemptId()); assertNull(output.getStorageChecksumType());
        assertEquals(ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT, output.getVerificationProof());
        assertEquals(checksum(), output.getStorageChecksumValue()); assertEquals(transfer.getWorkerWholeSha256(), output.getSha256());
    }
    @Test void explicitFullObjectProofIsPreserved() {
        var transfer = transfer(); transfer.recordVerification("v1", "SHA256", "FULL_OBJECT", checksum(), now);
        assertEquals("FULL_OBJECT", RenderOutput.verifiedS3(transfer, now).getStorageChecksumType());
    }
    @Test void rejectsUnverifiedHeldCompositeAndDifferentChecksum() {
        var unverified = transfer(); assertThrows(IllegalArgumentException.class, () -> RenderOutput.verifiedS3(unverified, now));
        var composite = transfer(); composite.recordVerification("v1", "SHA256", "COMPOSITE", checksum(), now);
        assertThrows(IllegalArgumentException.class, () -> RenderOutput.verifiedS3(composite, now));
        var different = transfer(); different.recordAuthorizedPutVerification("v1", "wrong", now);
        assertThrows(IllegalArgumentException.class, () -> RenderOutput.verifiedS3(different, now));
        var held = transfer(); held.recordAuthorizedPutVerification("v1", checksum(), now); held.hold(now);
        assertThrows(IllegalArgumentException.class, () -> RenderOutput.verifiedS3(held, now));
    }
}
