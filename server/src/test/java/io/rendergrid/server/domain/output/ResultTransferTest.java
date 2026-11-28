package io.rendergrid.server.domain.output;

import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.ResultLocator;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;

class ResultTransferTest {
    @Test void authorizedPutPreservesMissingStorageTypeAndProofOnRetryAndHold() {
        ResultTransfer transfer = issued();
        assertThrows(IllegalStateException.class, () -> transfer.recordAuthorizedPutVerification("v1", CHECKSUM, NOW));
        transfer.recordPutAuthorization("b".repeat(64), NOW.plusSeconds(60), NOW);
        transfer.recordAuthorizedPutVerification("v1", CHECKSUM, NOW);
        transfer.recordAuthorizedPutVerification("v1", CHECKSUM, NOW.plusSeconds(1));
        assertNull(transfer.getStorageChecksumType());
        assertEquals(ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT, transfer.getVerificationProof());
        assertEquals(NOW, transfer.getUpdatedAt());
        assertThrows(IllegalStateException.class, () -> transfer.recordVerification("v1", "SHA256", "FULL_OBJECT", CHECKSUM, NOW));
        transfer.hold(NOW.plusSeconds(2));
        assertEquals(ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT, transfer.getVerificationProof());
        assertEquals("v1", transfer.getVersionId());
        assertThrows(IllegalStateException.class, () -> transfer.recordAuthorizedPutVerification("v1", CHECKSUM, NOW));
    }
    private static final Instant NOW = Instant.parse("2026-11-27T00:00:00Z");
    private static final String CLAIM = "a".repeat(64);
    private static final String CHECKSUM = "storage-composite-2";

    private ResultTransfer issued() {
        return new ResultTransfer(UUID.randomUUID(), 1, 2, 3, "b".repeat(64),
                ResultTransfer.Purpose.CANDIDATE, "test", "attempt/2/transfer", 100, "EXR", CLAIM, NOW);
    }
    @Test void legacyOutputKeepsDiskLocationAndConstructor() {
        RenderOutput output = new RenderOutput(1L, 2L, "attempt-results/2/result", "EXR", 100, NOW);
        assertEquals(ResultStorageBackend.DISK, output.getStorageBackend());
        assertEquals(ResultLocator.disk(output.getStoragePath()), output.locator());
    }
    @Test void s3LocatorHasExactVersionWithoutDiskPath() {
        ResultLocator locator = ResultLocator.s3("bucket", "key", "version-1");
        assertNull(locator.storagePath()); assertEquals("version-1", locator.versionId());
        assertThrows(IllegalArgumentException.class,
                () -> new ResultLocator(ResultStorageBackend.S3, "disk", "bucket", "key", "version"));
        assertThrows(IllegalArgumentException.class,
                () -> new ResultLocator(ResultStorageBackend.DISK, "disk", "bucket", null, null));
    }
    @ParameterizedTest @NullAndEmptySource @ValueSource(strings = {" ", "null"})
    void missingVersionCannotBeALocatorAndHoldsTransfer(String version) {
        assertThrows(IllegalArgumentException.class, () -> ResultLocator.s3("bucket", "key", version));
        ResultTransfer transfer = issued();
        transfer.recordVerification(version, "SHA256", "COMPOSITE", CHECKSUM, NOW);
        assertEquals(ResultTransfer.State.HELD, transfer.getState());
        assertTrue(transfer.recordedLocator().isEmpty()); assertEquals(CLAIM, transfer.getWorkerWholeSha256());
    }
    @Test void recordsClaimAndStorageChecksumSeparatelyWithoutCompletingATask() {
        ResultTransfer transfer = issued();
        transfer.recordVerification("v1", "SHA256", "COMPOSITE", CHECKSUM, NOW);
        assertEquals(ResultTransfer.State.VERIFIED, transfer.getState());
        assertEquals(CLAIM, transfer.getWorkerWholeSha256());
        assertEquals(CHECKSUM, transfer.getStorageChecksumValue());
        assertEquals("v1", transfer.recordedLocator().orElseThrow().versionId());
    }
    @Test void sameVerificationIsIdempotentAndDifferentPinIsRejected() {
        ResultTransfer transfer = issued();
        transfer.recordVerification("v1", "SHA256", "FULL_OBJECT", CHECKSUM, NOW);
        transfer.recordVerification("v1", "SHA256", "FULL_OBJECT", CHECKSUM, NOW.plusSeconds(1));
        assertEquals(NOW, transfer.getUpdatedAt());
        assertEquals(ResultTransfer.State.VERIFIED, transfer.getState());
        assertEquals("SHA256", transfer.getStorageChecksumAlgorithm());
        assertEquals("FULL_OBJECT", transfer.getStorageChecksumType());
        assertEquals(CHECKSUM, transfer.getStorageChecksumValue());
        assertThrows(IllegalStateException.class,
                () -> transfer.recordVerification("v2", "SHA256", "FULL_OBJECT", CHECKSUM, NOW));
        assertEquals("v1", transfer.getVersionId());
    }
    @Test void holdPreservesExistingEvidenceAndDoesNotAutomaticallyResume() {
        ResultTransfer transfer = issued();
        transfer.bindMultipartUpload("upload", NOW);
        transfer.recordVerification("v1", "SHA256", "COMPOSITE", CHECKSUM, NOW);
        transfer.hold(NOW.plusSeconds(1));
        assertEquals(ResultTransfer.State.HELD, transfer.getState());
        assertEquals(NOW.plusSeconds(1), transfer.getUpdatedAt());
        assertEquals("v1", transfer.getVersionId()); assertEquals("upload", transfer.getMultipartUploadId());
        assertEquals(CHECKSUM, transfer.getStorageChecksumValue());
        assertThrows(IllegalStateException.class,
                () -> transfer.recordVerification("v1", "SHA256", "COMPOSITE", CHECKSUM, NOW));
    }
    static Stream<Arguments> invalidVerifiedEvidence() {
        return Stream.of(
                Arguments.of(null, "SHA256", "COMPOSITE", CHECKSUM),
                Arguments.of("", "SHA256", "COMPOSITE", CHECKSUM),
                Arguments.of(" ", "SHA256", "COMPOSITE", CHECKSUM),
                Arguments.of("null", "SHA256", "COMPOSITE", CHECKSUM),
                Arguments.of("v2", "SHA256", "COMPOSITE", CHECKSUM),
                Arguments.of("v1", "SHA256", "COMPOSITE", "different"),
                Arguments.of("v1", "MD5", "COMPOSITE", CHECKSUM),
                Arguments.of("v1", "SHA256", "ETAG", CHECKSUM),
                Arguments.of("v1", "SHA256", "COMPOSITE", null));
    }
    @ParameterizedTest @MethodSource("invalidVerifiedEvidence")
    void verifiedInvalidEvidenceKeepsAllRecordedData(String version, String algorithm, String type, String value) {
        ResultTransfer transfer = issued();
        transfer.bindMultipartUpload("upload", NOW);
        transfer.recordVerification("v1", "SHA256", "COMPOSITE", CHECKSUM, NOW);
        assertThrows(IllegalStateException.class,
                () -> transfer.recordVerification(version, algorithm, type, value, NOW.plusSeconds(10)));
        assertEquals(ResultTransfer.State.VERIFIED, transfer.getState());
        assertEquals("v1", transfer.getVersionId()); assertEquals("SHA256", transfer.getStorageChecksumAlgorithm());
        assertEquals("COMPOSITE", transfer.getStorageChecksumType()); assertEquals(CHECKSUM, transfer.getStorageChecksumValue());
        assertEquals("upload", transfer.getMultipartUploadId()); assertEquals(CLAIM, transfer.getWorkerWholeSha256());
        assertEquals(NOW, transfer.getUpdatedAt());
    }
    @ParameterizedTest @NullAndEmptySource @ValueSource(strings = {" ", "null"})
    void heldMissingVersionCannotMutateOrResume(String version) {
        ResultTransfer transfer = issued();
        transfer.hold(NOW);
        assertThrows(IllegalStateException.class,
                () -> transfer.recordVerification(version, "SHA256", "COMPOSITE", CHECKSUM, NOW.plusSeconds(10)));
        assertEquals(ResultTransfer.State.HELD, transfer.getState()); assertEquals(NOW, transfer.getUpdatedAt());
        assertTrue(transfer.recordedLocator().isEmpty());
    }
    @Test void uploadIdCannotBeRebound() {
        ResultTransfer transfer = issued();
        transfer.bindMultipartUpload("upload-1", NOW); transfer.bindMultipartUpload("upload-1", NOW);
        assertThrows(IllegalStateException.class, () -> transfer.bindMultipartUpload("upload-2", NOW));
        assertEquals("upload-1", transfer.getMultipartUploadId());
    }
    @Test void rejectsInvalidEvidenceBeforeMutation() {
        ResultTransfer transfer = issued();
        assertThrows(IllegalArgumentException.class,
                () -> transfer.recordVerification("v1", "MD5", "FULL_OBJECT", CHECKSUM, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> transfer.recordVerification("v1", "SHA256", "ETAG", CHECKSUM, NOW));
        assertEquals(ResultTransfer.State.ISSUED, transfer.getState());
        assertTrue(transfer.recordedLocator().isEmpty());
    }
    @Test void rejectsInvalidOwnershipAndClaim() {
        assertThrows(IllegalArgumentException.class, () -> new ResultTransfer(UUID.randomUUID(), 0, 2, 3,
                "b".repeat(64), ResultTransfer.Purpose.NORMAL, "bucket", "key", 100, "EXR", CLAIM, NOW));
        assertThrows(IllegalArgumentException.class, () -> new ResultTransfer(UUID.randomUUID(), 1, 2, 3,
                "bad", ResultTransfer.Purpose.NORMAL, "bucket", "key", 100, "EXR", CLAIM, NOW));
    }
}
