package io.rendergrid.spike;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;

/** 정상 소형 전송과 자기 데이터의 Complete 무결성 검사를 모의 pin에 연결한다. */
public final class MultipartPinProbe {
    final URI endpoint;
    final String bucket;
    final Path output;
    final List<Map<String, Object>> cases = new ArrayList<>();
    final AtomicInteger decisionGet = new AtomicInteger(), diagnosticGet = new AtomicInteger();
    final ThreadLocal<Boolean> diagnostic = ThreadLocal.withInitial(() -> false);
    S3Client server;
    S3Presigner presigner;
    long logicalUploadBytes;
    record Uploaded(int http, String etag, String checksum, String versionId) {}

    MultipartPinProbe(URI endpoint, String bucket, Path output) {
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost()) || !bucket.matches("issue154-[a-f0-9]{32}"))
            throw new IllegalArgumentException("전용 loopback 버킷만 허용합니다.");
        this.endpoint = endpoint; this.bucket = bucket; this.output = output;
    }
    public static void main(String[] args) throws Exception {
        var probe = new MultipartPinProbe(URI.create(args[0]), args[1], Path.of(args[2]));
        var credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(System.getenv("SPIKE_ACCESS"), System.getenv("SPIKE_SECRET")));
        try (var client = S3Client.builder().endpointOverride(probe.endpoint).region(Region.US_EAST_1).forcePathStyle(true).credentialsProvider(credentials)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED).responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(10)))
                .overrideConfiguration(ClientOverrideConfiguration.builder().retryPolicy(RetryPolicy.none()).apiCallTimeout(Duration.ofSeconds(15))
                        .addExecutionInterceptor(new ExecutionInterceptor() {
                            @Override public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
                                if (context.request() instanceof GetObjectRequest) {
                                    if (probe.diagnostic.get()) probe.diagnosticGet.incrementAndGet(); else probe.decisionGet.incrementAndGet();
                                }
                            }
                        }).build()).build();
             var signer = S3Presigner.builder().endpointOverride(probe.endpoint).region(Region.US_EAST_1).credentialsProvider(credentials)
                     .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            probe.server = client; probe.presigner = signer;
            try { probe.run(); }
            catch (Exception failure) { probe.record("probe_interrupted", "FAIL", Map.of("exceptionType", failure.getClass().getSimpleName())); throw failure; }
            finally { probe.save(); }
        }
    }
    void run() throws Exception {
        record("security_and_version_deletion", "BLOCKED", Map.of("requestsExecuted", 0, "reason", "PLATFORM_SAFETY_BOUNDARY_UNCHANGED"));
        server.createBucket(b -> b.bucket(bucket));
        server.putBucketVersioning(b -> b.bucket(bucket).versioningConfiguration(v -> v.status(BucketVersioningStatus.ENABLED)));
        multipart(); normalAbort();
        S3Probe.check(decisionGet.get() == 0, "확정 판단에 전체 GET을 사용했습니다.");
    }
    void multipart() throws Exception {
        String key = "incoming/attempt-1/multipart";
        byte[] first = S3Probe.bytes(5 * 1024 * 1024, 154), last = S3Probe.bytes(1024 * 1024, 155), full = join(first, last);
        var binding = new PinModel.Binding(1, 1, "a".repeat(64));
        var transfer = new PinModel.Transfer("transfer-" + bucket.substring(9), key, binding, full.length, b64(full));
        String id = server.createMultipartUpload(b -> b.bucket(bucket).key(key).checksumAlgorithm(ChecksumAlgorithm.SHA256).checksumType(ChecksumType.COMPOSITE)).uploadId();
        var a = uploadPart(key, id, 1, first); var b = uploadPart(key, id, 2, last);
        var parts = List.of(new PinModel.PartRecord(1, first.length, b64(first), a.etag()), new PinModel.PartRecord(2, last.length, b64(last), b.etag()));
        var manifest = new PinModel.Manifest(transfer, id, parts);
        var listed = server.listParts(r -> r.bucket(bucket).key(key).uploadId(id)).parts().stream()
                .map(p -> new PinModel.PartRecord(p.partNumber(), p.size(), p.checksumSHA256(), p.eTag())).toList();
        record("strict_listparts_reproduction", PinModel.validManifest(manifest, manifest, listed) ? "PASS" : "HELD", Map.of(
                "expectedParts", parts.size(), "listedParts", listed.size(), "diagnostic", PinModel.partDiagnostics(parts, listed)));
        var receipts = List.of(new CompletionEvidence.Receipt(1, a.http(), b64(first), a.checksum(), a.etag()),
                new CompletionEvidence.Receipt(2, b.http(), b64(last), b.checksum(), b.etag()));
        var preliminary = CompletionEvidence.beforeComplete(manifest, manifest, receipts, listed);
        record("signed_upload_receipts_and_supported_listparts", preliminary.accepted() ? "READY_FOR_COMPLETE_PROOF" : "HELD", Map.of(
                "reason", preliminary.reason(), "receipts", receipts.stream().map(r -> Map.of("partNumber", r.number(), "http", r.http(),
                        "signedSha256", r.signedSha256(), "responseChecksum", string(r.responseSha256()), "etag", string(r.etag()))).toList()));
        if (!preliminary.accepted()) return;
        String composite = PinModel.composite(parts);
        // 자기 정상 데이터의 무결성 검사다. 권한·삭제·다른 객체 공격은 실행하지 않는다.
        for (String mode : List.of("MISSING_PART", "WRONG_PART", "WRONG_COMPOSITE")) {
            if (!integrityRejection(manifest, composite, mode, mode.equals("MISSING_PART") ? "InvalidRequest" : "BadDigest")) {
                record("complete_validation_proof", "HELD", Map.of("reason", "EXPECTED_STORAGE_REJECTION_NOT_OBSERVED")); return;
            }
        }
        var completed = server.completeMultipartUpload(completeRequest(manifest, composite, "VALID"));
        if (completed.versionId() == null) { record("complete_response_version", "HELD", Map.of("reason", "MISSING_VERSION_ID")); return; }
        var head = server.headObject(r -> r.bucket(bucket).key(key).versionId(completed.versionId()).checksumMode(ChecksumMode.ENABLED));
        boolean bound = CompletionEvidence.finalChecksum(composite, completed.checksumSHA256(), head.checksumSHA256(), head.checksumTypeAsString());
        record("complete_and_exact_version_head", bound ? "PASS" : "HELD", Map.of("http", completed.sdkHttpResponse().statusCode(),
                "responseVersionId", completed.versionId(), "headVersionId", string(head.versionId()), "headSize", head.contentLength(),
                "expectedComposite", composite, "responseComposite", string(completed.checksumSHA256()), "headComposite", string(head.checksumSHA256()),
                "headChecksumType", string(head.checksumTypeAsString())));
        if (!bound) return;
        var model = new PinModel();
        var h = new PinModel.Head(head.versionId(), head.contentLength(), head.checksumSHA256());
        var pin = model.confirm(transfer, transfer, completed.versionId(), h, composite, "SHA256_COMPOSITE");
        var duplicate = model.confirm(transfer, transfer, completed.versionId(), h, composite, "SHA256_COMPOSITE");
        var missing = new PinModel().confirm(transfer, transfer, null, null, composite, "SHA256_COMPOSITE");
        var other = model.lookup(transfer.id(), new PinModel.Binding(2, 1, binding.fingerprint()));
        S3Probe.check("CONFIRMED".equals(pin.status()) && "ALREADY_CONFIRMED".equals(duplicate.status()) && "HELD".equals(missing.status()) && "HELD".equals(other.status()), "모의 확정 경계 불일치");
        verifyDiagnostic(key, pin.pin().versionId(), full);
        byte[] next = S3Probe.bytes(1024, 156);
        var newGrant = presigner.presignPutObject(r -> r.signatureDuration(Duration.ofSeconds(30)).putObjectRequest(p -> p.bucket(bucket).key(key).checksumSHA256(b64(next))));
        var newer = send(newGrant.url().toURI(), newGrant.signedHeaders(), next);
        var retained = server.headObject(r -> r.bucket(bucket).key(key).versionId(pin.pin().versionId()).checksumMode(ChecksumMode.ENABLED));
        S3Probe.check(composite.equals(retained.checksumSHA256()) && retained.contentLength() == full.length, "기존 pin HEAD 변경");
        verifyDiagnostic(key, pin.pin().versionId(), full);
        record("model_pin_retry_loss_and_normal_new_version", "PASS_MODEL_AND_DIAGNOSTIC", Map.of("modelPinVersionId", pin.pin().versionId(),
                "newAuthorizedVersionId", string(newer.versionId()), "duplicateFinish", duplicate.status(), "missingResponseVersion", missing.status(),
                "otherOwnerModelOnly", other.status(), "claimedFullFileSha256Base64", transfer.claimedFullSha256(), "diagnosticFullSha256Hex", S3Probe.sha(full),
                "storageVerifiedComposite", composite, "wholeShaIndependentlyVerifiedForDecision", false, "tcpResponseLossInjected", false));
    }
    Uploaded uploadPart(String key, String id, int number, byte[] data) throws Exception {
        PresignedUploadPartRequest signed = presigner.presignUploadPart(r -> r.signatureDuration(Duration.ofSeconds(30))
                .uploadPartRequest(p -> p.bucket(bucket).key(key).uploadId(id).partNumber(number).checksumSHA256(b64(data))));
        S3Probe.check(signed.signedHeaders().keySet().stream().anyMatch(h -> h.equalsIgnoreCase("x-amz-checksum-sha256")), "part SHA 서명 누락");
        return send(signed.url().toURI(), signed.signedHeaders(), data);
    }
    boolean integrityRejection(PinModel.Manifest manifest, String composite, String mode, String expectedCode) throws Exception {
        try {
            var accepted = server.completeMultipartUpload(completeRequest(manifest, composite, mode));
            record("complete_" + mode, "FAIL_UNEXPECTED_ACCEPTANCE", Map.of("http", accepted.sdkHttpResponse().statusCode())); return false;
        } catch (S3Exception failure) {
            String code = S3Probe.safeCode(failure.awsErrorDetails() == null ? null : failure.awsErrorDetails().errorCode());
            boolean expected = failure.statusCode() == 400 && expectedCode.equals(code);
            record("complete_" + mode, expected ? "PASS_STORAGE_INTEGRITY_REJECTION" : "UNEXPECTED_REJECTION", Map.of("http", failure.statusCode(), "code", code)); return expected;
        }
    }
    CompleteMultipartUploadRequest completeRequest(PinModel.Manifest manifest, String composite, String mode) {
        var parts = new ArrayList<CompletedPart>();
        for (var p : manifest.parts()) {
            String sha = p.sha256();
            if (p.number() == 1 && mode.equals("MISSING_PART")) sha = null;
            if (p.number() == 1 && mode.equals("WRONG_PART")) sha = b64(new byte[1]);
            parts.add(CompletedPart.builder().partNumber(p.number()).eTag(p.etag()).checksumSHA256(sha).build());
        }
        return CompleteMultipartUploadRequest.builder().bucket(bucket).key(manifest.transfer().key()).uploadId(manifest.uploadId())
                .checksumType(ChecksumType.COMPOSITE).checksumSHA256(mode.equals("WRONG_COMPOSITE") ? b64(new byte[1]) + "-2" : composite)
                .multipartUpload(m -> m.parts(parts)).build();
    }
    void normalAbort() throws Exception {
        String key = "incoming/attempt-1/normal-abort", id = server.createMultipartUpload(r -> r.bucket(bucket).key(key)).uploadId();
        var response = server.abortMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(id));
        boolean absent = server.listMultipartUploads(r -> r.bucket(bucket)).uploads().stream().noneMatch(u -> u.uploadId().equals(id));
        record("normal_owned_multipart_abort", absent ? "PASS" : "FAIL", Map.of("http", response.sdkHttpResponse().statusCode(), "ownUploadAbsent", absent));
    }
    Uploaded send(URI uri, Map<String, List<String>> headers, byte[] data) throws Exception {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15));
        headers.forEach((k, values) -> { if (!k.equalsIgnoreCase("host")) values.forEach(v -> request.header(k, v)); });
        logicalUploadBytes += data.length;
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request.PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.discarding());
            S3Probe.check(response.statusCode() == 200, "정상 허가 업로드 실패");
            return new Uploaded(response.statusCode(), response.headers().firstValue("etag").orElse(null), response.headers().firstValue("x-amz-checksum-sha256").orElse(null), response.headers().firstValue("x-amz-version-id").orElse(null));
        }
    }
    void verifyDiagnostic(String key, String version, byte[] expected) throws Exception {
        diagnostic.set(true);
        try { S3Probe.check(S3Probe.sha(expected).equals(S3Probe.sha(server.getObjectAsBytes(r -> r.bucket(bucket).key(key).versionId(version)).asByteArray())), "진단 GET SHA 불일치"); }
        finally { diagnostic.set(false); }
    }
    static String b64(byte[] bytes) { try { return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)); } catch (Exception failure) { throw new IllegalStateException("SHA256 계산 실패", failure); } }
    static String string(String text) { return text == null ? "ABSENT" : text; }
    static byte[] join(byte[] a, byte[] b) { byte[] data = new byte[a.length + b.length]; System.arraycopy(a, 0, data, 0, a.length); System.arraycopy(b, 0, data, a.length, b.length); return data; }
    void record(String name, String status, Map<String, ?> extra) throws Exception { var row = new LinkedHashMap<String, Object>(); row.put("case", name); row.put("status", status); row.putAll(extra); cases.add(row); save(); }
    void save() throws Exception { Files.writeString(output, S3Probe.json(Map.of("scope", "NORMAL_MULTIPART_AND_OWN_DATA_INTEGRITY_WITH_IN_MEMORY_PIN_NO_DB", "cases", cases,
            "logicalClientBodyBytes", logicalUploadBytes, "serverDecisionGetRequests", decisionGet.get(), "testDiagnosticGetRequests", diagnosticGet.get(),
            "sdk", "2.59.10", "checksumCalculation", "WHEN_REQUIRED", "checksumValidation", "WHEN_REQUIRED", "automaticRetries", 0))); }
}
