package io.rendergrid.spike;

import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompletionEvidenceTest {
    final String sha = Base64.getEncoder().encodeToString(new byte[32]);
    final PinModel.Binding binding = new PinModel.Binding(1, 1, "a".repeat(64));
    final PinModel.Transfer transfer = new PinModel.Transfer("transfer", "incoming/part", binding, 6L * 1024 * 1024, sha);
    final List<PinModel.PartRecord> parts = List.of(new PinModel.PartRecord(1, 5L * 1024 * 1024, sha, "\"etag1\""), new PinModel.PartRecord(2, 1024 * 1024, sha, "\"etag2\""));
    final List<CompletionEvidence.Receipt> receipts = List.of(new CompletionEvidence.Receipt(1, 200, sha, sha, "\"etag1\""), new CompletionEvidence.Receipt(2, 200, sha, sha, "\"etag2\""));
    final List<PinModel.PartRecord> listed = List.of(new PinModel.PartRecord(1, 5L * 1024 * 1024, null, "etag1"), new PinModel.PartRecord(2, 1024 * 1024, null, "etag2"));
    PinModel.Manifest manifest() { return new PinModel.Manifest(transfer, "upload", parts); }
    @Test void strictGuardRemainsHeldButAlternativeOnlyPreparesForProof() {
        assertFalse(PinModel.validManifest(manifest(), manifest(), listed));
        var check = CompletionEvidence.beforeComplete(manifest(), manifest(), receipts, listed);
        assertTrue(check.accepted()); assertEquals("READY_FOR_STORAGE_COMPLETE_PROOF", check.reason());
    }
    @Test void missingReceiptChecksumCannotBeSilentlyIgnored() {
        var missing = List.of(new CompletionEvidence.Receipt(1, 200, sha, null, "etag1"), receipts.get(1));
        assertFalse(CompletionEvidence.beforeComplete(manifest(), manifest(), missing, listed).accepted());
    }
    @Test void signedAndResponseChecksumMustBothMatch() {
        for (var wrong : List.of(new CompletionEvidence.Receipt(1, 200, "wrong", sha, "etag1"), new CompletionEvidence.Receipt(1, 200, sha, "wrong", "etag1"), new CompletionEvidence.Receipt(1, 400, sha, sha, "etag1")))
            assertFalse(CompletionEvidence.beforeComplete(manifest(), manifest(), List.of(wrong, receipts.get(1)), listed).accepted());
    }
    @Test void presentStorageChecksumStillMustMatch() {
        var wrong = List.of(new PinModel.PartRecord(1, listed.getFirst().size(), "wrong", "etag1"), listed.get(1));
        assertFalse(CompletionEvidence.beforeComplete(manifest(), manifest(), receipts, wrong).accepted());
    }
    @Test void numberSizeEtagAndBindingAreNotDropped() {
        for (var wrong : List.of(new PinModel.PartRecord(3, listed.getFirst().size(), null, "etag1"), new PinModel.PartRecord(1, 1, null, "etag1"), new PinModel.PartRecord(1, listed.getFirst().size(), null, "different")))
            assertFalse(CompletionEvidence.beforeComplete(manifest(), manifest(), receipts, List.of(wrong, listed.get(1))).accepted());
        assertFalse(CompletionEvidence.beforeComplete(manifest(), new PinModel.Manifest(transfer, "other-upload", parts), receipts, listed).accepted());
    }
    @Test void quoteNormalizationIsNotEtagValueNormalization() {
        assertTrue(CompletionEvidence.etag("\"opaque\"", "opaque"));
        assertFalse(CompletionEvidence.etag("opaque", "different"));
        assertFalse(CompletionEvidence.etag("opaque", "OPAQUE"));
    }
    @Test void transferAttemptRoundAndFingerprintRemainBound() {
        for (var binding : List.of(new PinModel.Binding(2, 1, this.binding.fingerprint()), new PinModel.Binding(1, 2, this.binding.fingerprint()), new PinModel.Binding(1, 1, "b".repeat(64)))) {
            var changed = new PinModel.Transfer(transfer.id(), transfer.key(), binding, transfer.size(), sha);
            assertFalse(CompletionEvidence.beforeComplete(manifest(), new PinModel.Manifest(changed, "upload", parts), receipts, listed).accepted());
        }
    }
    @Test void completeHeadCompositeAndTypeAllRequired() {
        String composite = PinModel.composite(parts);
        assertTrue(CompletionEvidence.finalChecksum(composite, composite, composite, "COMPOSITE"));
        assertFalse(CompletionEvidence.finalChecksum(composite, null, composite, "COMPOSITE"));
        assertFalse(CompletionEvidence.finalChecksum(composite, composite, "wrong", "COMPOSITE"));
        assertFalse(CompletionEvidence.finalChecksum(composite, composite, composite, "FULL_OBJECT"));
    }
    @Test void absentVersionDoesNotTriggerLatestGuess() {
        assertEquals("HELD", new PinModel().confirm(transfer, transfer, null, null, sha, "SHA256_COMPOSITE").status());
    }
    @Test void duplicatePinAndOtherOwnerModelOnly() {
        var model = new PinModel(); var head = new PinModel.Head("version1", transfer.size(), sha);
        assertEquals("CONFIRMED", model.confirm(transfer, transfer, "version1", head, sha, "SINGLE_SHA256").status());
        assertEquals("ALREADY_CONFIRMED", model.confirm(transfer, transfer, "version1", head, sha, "SINGLE_SHA256").status());
        assertEquals("HELD", model.lookup(transfer.id(), new PinModel.Binding(2, 1, binding.fingerprint())).status());
    }
}
