package io.rendergrid.spike;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 실제 DB 없이 짧은 최종 소유권 재검사만 모델링한다. */
final class PinModel {
    record Binding(long attemptId, int round, String fingerprint) {}
    record Transfer(String id, String key, Binding binding, long size, String claimedFullSha256) {}
    record PartRecord(int number, long size, String sha256, String etag) {}
    record Manifest(Transfer transfer, String uploadId, List<PartRecord> parts) {
        Manifest { parts = List.copyOf(parts); }
    }
    record Head(String versionId, long size, String checksum) {}
    record Pin(Transfer transfer, String versionId, String verifiedChecksum, String checksumKind) {}
    record Decision(String status, Pin pin) {}
    private final Map<String, Pin> confirmed = new LinkedHashMap<>();

    /** versionId나 검증한 HEAD가 불명확하면 latest로 추측하지 않고 보류한다. */
    synchronized Decision confirm(Transfer issued, Transfer request, String responseVersion, Head head,
                                  String expectedStorageChecksum, String kind) {
        if (!issued.equals(request) || issued.binding().attemptId() < 1 || issued.binding().round() < 1
                || !issued.binding().fingerprint().matches("[a-f0-9]{64}") || !digest(issued.claimedFullSha256())
                || responseVersion == null || responseVersion.isBlank() || head == null || expectedStorageChecksum == null
                || !responseVersion.equals(head.versionId()) || issued.size() != head.size()
                || !expectedStorageChecksum.equals(head.checksum())) return new Decision("HELD", null);
        Pin previous = confirmed.get(issued.id());
        if (previous != null) return previous.transfer().equals(issued) ? new Decision("ALREADY_CONFIRMED", previous) : new Decision("HELD", null);
        Pin pin = new Pin(issued, responseVersion, expectedStorageChecksum, kind);
        confirmed.put(issued.id(), pin);
        return new Decision("CONFIRMED", pin);
    }
    synchronized Decision lookup(String id, Binding caller) {
        Pin pin = confirmed.get(id);
        return pin != null && pin.transfer().binding().equals(caller) ? new Decision("CONFIRMED", pin) : new Decision("HELD", null);
    }

    /** manifest와 storage가 검증한 ListParts를 대조하며 전체 파일 SHA는 도출하지 않는다. */
    static boolean validManifest(Manifest issued, Manifest request, List<PartRecord> storageParts) {
        if (!issued.transfer().equals(request.transfer()) || !issued.uploadId().equals(request.uploadId())
                || request.parts().isEmpty() || request.parts().size() != storageParts.size()
                || request.parts().size() > 10000) return false;
        long total = 0;
        try {
            for (int index = 0; index < request.parts().size(); index++) {
                PartRecord part = request.parts().get(index);
                if (part.number() != index + 1 || part.size() < 1 || !digest(part.sha256()) || part.etag() == null || part.etag().isBlank()
                        || (index < request.parts().size() - 1 && part.size() < 5L * 1024 * 1024)
                        || !part.equals(storageParts.get(index)) || !part.equals(issued.parts().get(index))) return false;
                total = Math.addExact(total, part.size());
            }
        } catch (ArithmeticException | IndexOutOfBoundsException failure) { return false; }
        return total == request.transfer().size();
    }
    static boolean digest(String sha) { try { return sha != null && Base64.getDecoder().decode(sha).length == 32; } catch (IllegalArgumentException failure) { return false; } }
    /** 진단 전용이다. 표현 차이를 기록해도 실제 manifest 검사는 완화하지 않는다. */
    static List<Map<String, Object>> partDiagnostics(List<PartRecord> expected, List<PartRecord> actual) {
        var result = new ArrayList<Map<String, Object>>();
        for (int index = 0; index < Math.min(expected.size(), actual.size()); index++) {
            PartRecord a = expected.get(index), b = actual.get(index);
            result.add(Map.of("index", index, "partNumberMatches", a.number() == b.number(), "sizeMatches", a.size() == b.size(),
                    "storageChecksumPresent", b.sha256() != null, "checksumMatches", Objects.equals(a.sha256(), b.sha256()),
                    "etagMatches", Objects.equals(a.etag(), b.etag()), "etagQuoteOnlyDifference", !Objects.equals(a.etag(), b.etag()) && Objects.equals(unquote(a.etag()), unquote(b.etag()))));
        }
        return List.copyOf(result);
    }
    private static String unquote(String value) {
        return value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"") ? value.substring(1, value.length() - 1) : value;
    }
    static String composite(List<PartRecord> parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (PartRecord part : parts) digest.update(Base64.getDecoder().decode(part.sha256()));
            return Base64.getEncoder().encodeToString(digest.digest()) + "-" + parts.size();
        } catch (Exception failure) { throw new IllegalArgumentException("합성 체크섬 계산에 실패했습니다.", failure); }
    }
}
