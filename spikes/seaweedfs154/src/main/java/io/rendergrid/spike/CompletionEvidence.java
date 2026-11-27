package io.rendergrid.spike;

import java.util.List;
import java.util.Objects;

/** ListParts 응답 부재를 무시하지 않고 part 응답과 Complete 검증을 함께 요구하는 별도 모델. */
final class CompletionEvidence {
    record Receipt(int number, int http, String signedSha256, String responseSha256, String etag) {}
    record Check(boolean accepted, String reason) {}

    static Check beforeComplete(PinModel.Manifest approved, PinModel.Manifest submitted, List<Receipt> receipts,
                                List<PinModel.PartRecord> listed) {
        if (!approved.transfer().equals(submitted.transfer()) || !approved.uploadId().equals(submitted.uploadId())) return new Check(false, "BINDING_MISMATCH");
        var parts = submitted.parts();
        if (parts.isEmpty() || parts.size() != receipts.size() || parts.size() != listed.size() || parts.size() != approved.parts().size()) return new Check(false, "PART_COUNT");
        long total = 0;
        try {
            for (int i = 0; i < parts.size(); i++) {
                var p = parts.get(i); var r = receipts.get(i); var s = listed.get(i);
                if (!p.equals(approved.parts().get(i)) || p.number() != i + 1 || r.number() != p.number() || s.number() != p.number()) return new Check(false, "PART_IDENTITY");
                if (p.size() < 1 || (i < parts.size() - 1 && p.size() < 5L * 1024 * 1024) || p.size() != s.size()) return new Check(false, "PART_SIZE");
                if (!PinModel.digest(p.sha256()) || r.http() != 200 || !p.sha256().equals(r.signedSha256()) || !p.sha256().equals(r.responseSha256())) return new Check(false, "SIGNED_AND_RESPONSE_CHECKSUM_REQUIRED");
                if (s.sha256() != null && !p.sha256().equals(s.sha256())) return new Check(false, "PRESENT_STORAGE_CHECKSUM_MISMATCH");
                if (!etag(p.etag(), r.etag()) || !etag(p.etag(), s.etag())) return new Check(false, "PART_ETAG");
                total = Math.addExact(total, p.size());
            }
        } catch (ArithmeticException failure) { return new Check(false, "SIZE_OVERFLOW"); }
        return total == submitted.transfer().size() ? new Check(true, "READY_FOR_STORAGE_COMPLETE_PROOF") : new Check(false, "TOTAL_SIZE");
    }
    static boolean finalChecksum(String expectedComposite, String completeChecksum, String headChecksum, String checksumType) {
        return "COMPOSITE".equals(checksumType) && expectedComposite.equals(completeChecksum) && expectedComposite.equals(headChecksum);
    }
    static boolean etag(String a, String b) { return a != null && b != null && !a.isBlank() && !b.isBlank() && Objects.equals(unquote(a), unquote(b)); }
    private static String unquote(String value) { return value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"") ? value.substring(1, value.length() - 1) : value; }
}
