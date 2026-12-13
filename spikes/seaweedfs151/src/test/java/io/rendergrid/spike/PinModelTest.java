package io.rendergrid.spike;

import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PinModelTest {
    final String sha = Base64.getEncoder().encodeToString(new byte[32]);
    final PinModel.Binding owner = new PinModel.Binding(1, 1, "a".repeat(64));
    final PinModel.Transfer transfer = new PinModel.Transfer("transfer", "incoming/attempt-1/result", owner, 6L * 1024 * 1024, sha);
    final List<PinModel.PartRecord> parts = List.of(new PinModel.PartRecord(1, 5L * 1024 * 1024, sha, "etag1"), new PinModel.PartRecord(2, 1024 * 1024, sha, "etag2"));
    PinModel.Manifest manifest() { return new PinModel.Manifest(transfer, "upload", parts); }
    @Test void exactResponseVersionIsPinned() {
        var decision = new PinModel().confirm(transfer, transfer, "version1", new PinModel.Head("version1", transfer.size(), sha), sha, "SINGLE_SHA256");
        assertEquals("CONFIRMED", decision.status()); assertEquals("version1", decision.pin().versionId());
    }
    @Test void missingResponseIsHeldWithoutLatestGuess() {
        assertEquals("HELD", new PinModel().confirm(transfer, transfer, null, null, sha, "SINGLE_SHA256").status());
    }
    @Test void sameTransferRetryKeepsFirstConfirmedIdentity() {
        var model = new PinModel(); model.confirm(transfer, transfer, "v1", new PinModel.Head("v1", transfer.size(), sha), sha, "SINGLE_SHA256");
        var retry = model.confirm(transfer, transfer, "v2", new PinModel.Head("v2", transfer.size(), sha), sha, "SINGLE_SHA256");
        assertEquals("ALREADY_CONFIRMED", retry.status()); assertEquals("v1", retry.pin().versionId());
    }
    @Test void anotherResultOrOwnerIsHeld() {
        var changed = new PinModel.Transfer(transfer.id(), transfer.key(), new PinModel.Binding(2, 1, owner.fingerprint()), transfer.size(), sha);
        assertEquals("HELD", new PinModel().confirm(transfer, changed, "v1", new PinModel.Head("v1", transfer.size(), sha), sha, "SINGLE_SHA256").status());
    }
    @Test void changedSizeOrClaimedFullShaIsHeld() {
        byte[] altered = new byte[32]; altered[0] = 1;
        for (var changed : List.of(new PinModel.Transfer(transfer.id(), transfer.key(), owner, 1, sha),
                new PinModel.Transfer(transfer.id(), transfer.key(), owner, transfer.size(), Base64.getEncoder().encodeToString(altered))))
            assertEquals("HELD", new PinModel().confirm(transfer, changed, "v1", new PinModel.Head("v1", transfer.size(), sha), sha, "SINGLE_SHA256").status());
    }
    @Test void wrongVersionSizeChecksumIsHeld() {
        for (var head : List.of(new PinModel.Head("v2", transfer.size(), sha), new PinModel.Head("v1", 1, sha), new PinModel.Head("v1", transfer.size(), "wrong")))
            assertEquals("HELD", new PinModel().confirm(transfer, transfer, "v1", head, sha, "SINGLE_SHA256").status());
    }
    @Test void lookupRequiresMatchingOwner() {
        var model = new PinModel(); model.confirm(transfer, transfer, "v1", new PinModel.Head("v1", transfer.size(), sha), sha, "SINGLE_SHA256");
        assertEquals("HELD", model.lookup(transfer.id(), new PinModel.Binding(2, 1, owner.fingerprint())).status());
    }
    @Test void correctOrderedManifestMatchesStorageParts() { assertTrue(PinModel.validManifest(manifest(), manifest(), parts)); }
    @Test void manifestBindingChangesAreRejected() {
        assertFalse(PinModel.validManifest(manifest(), new PinModel.Manifest(transfer, "other-upload", parts), parts));
        for (var binding : List.of(new PinModel.Binding(2, 1, owner.fingerprint()), new PinModel.Binding(1, 2, owner.fingerprint()), new PinModel.Binding(1, 1, "b".repeat(64)))) {
            var changed = new PinModel.Transfer(transfer.id(), transfer.key(), binding, transfer.size(), sha);
            assertFalse(PinModel.validManifest(manifest(), new PinModel.Manifest(changed, "upload", parts), parts));
        }
    }
    @Test void malformedOrReplacedPartsAreRejected() {
        for (var invalid : List.of(List.of(parts.get(1), parts.get(0)),
                List.of(parts.get(0), new PinModel.PartRecord(3, 1024 * 1024, sha, "etag2")),
                List.of(new PinModel.PartRecord(1, 5L * 1024 * 1024, null, "etag1"), parts.get(1)),
                List.of(new PinModel.PartRecord(1, 1, sha, "etag1"), parts.get(1)),
                List.of(new PinModel.PartRecord(1, 5L * 1024 * 1024, sha, "replaced"), parts.get(1))))
            assertFalse(PinModel.validManifest(manifest(), new PinModel.Manifest(transfer, "upload", invalid), parts));
        assertFalse(PinModel.validManifest(manifest(), manifest(), List.of(new PinModel.PartRecord(1, 5L * 1024 * 1024, sha, "replaced"), parts.get(1))));
    }
    @Test void fullFileShaRemainsTrustedClaimInCompositeModel() {
        String composite = PinModel.composite(parts);
        assertNotEquals(sha, composite);
        var pin = new PinModel().confirm(transfer, transfer, "v1", new PinModel.Head("v1", transfer.size(), composite), composite, "SHA256_COMPOSITE");
        assertEquals("CONFIRMED", pin.status()); assertEquals(sha, pin.pin().transfer().claimedFullSha256());
    }
    @Test void missingStorageChecksumIsHeldAndDiagnosedWithoutRelaxingValidation() {
        var missing = List.of(new PinModel.PartRecord(1, parts.getFirst().size(), null, "\"etag1\""), parts.get(1));
        assertFalse(PinModel.validManifest(manifest(), manifest(), missing));
        var row = PinModel.partDiagnostics(parts, missing).getFirst();
        assertEquals(false, row.get("storageChecksumPresent"));
        assertEquals(false, row.get("checksumMatches"));
        assertEquals(true, row.get("etagQuoteOnlyDifference"));
    }
}
