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
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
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
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;

/** 정상 허가 기능과 순수 확정 모델만 연결한다. 권한 공격과 실제 DB는 실행하지 않는다. */
public final class VersionPinProbe {
    final URI endpoint;
    final String bucket;
    final Path output;
    final PinModel model = new PinModel();
    final List<Map<String, Object>> cases = new ArrayList<>();
    final AtomicInteger decisionGet = new AtomicInteger(), diagnosticGet = new AtomicInteger();
    final ThreadLocal<Boolean> diagnostic = ThreadLocal.withInitial(() -> false);
    final PinModel.Binding binding = new PinModel.Binding(1, 1, "a".repeat(64));
    S3Client server;
    S3Presigner presigner;
    long logicalUploadBytes;
    record Upload(int status, String versionId, String etag) {}

    VersionPinProbe(URI endpoint, String bucket, Path output) {
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost()) || !bucket.matches("issue151-[a-f0-9]{32}"))
            throw new IllegalArgumentException("전용 loopback 버킷만 허용합니다.");
        this.endpoint = endpoint; this.bucket = bucket; this.output = output;
    }
    public static void main(String[] args) throws Exception {
        var probe = new VersionPinProbe(URI.create(args[0]), args[1], Path.of(args[2]));
        var credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(System.getenv("SPIKE_ACCESS"), System.getenv("SPIKE_SECRET")));
        try (var server = S3Client.builder().endpointOverride(probe.endpoint).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(credentials).requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(10)))
                .overrideConfiguration(ClientOverrideConfiguration.builder().retryPolicy(RetryPolicy.none()).apiCallTimeout(Duration.ofSeconds(15))
                        .addExecutionInterceptor(new ExecutionInterceptor() {
                            @Override public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
                                if (context.request() instanceof GetObjectRequest) {
                                    if (probe.diagnostic.get()) probe.diagnosticGet.incrementAndGet(); else probe.decisionGet.incrementAndGet();
                                }
                            }
                        }).build()).build();
             var presigner = S3Presigner.builder().endpointOverride(probe.endpoint).region(Region.US_EAST_1)
                     .credentialsProvider(credentials).serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            probe.server = server; probe.presigner = presigner;
            try { probe.run(); }
            catch (Exception failure) { probe.record("probe_interrupted", "FAIL", Map.of("exceptionType", failure.getClass().getSimpleName())); throw failure; }
            finally { probe.save(); }
        }
    }
    void run() throws Exception {
        server.createBucket(b -> b.bucket(bucket));
        // 새 일회용 버킷의 정상 준비이며 다른 주체의 관리 설정 변경 시도가 아니다.
        server.putBucketVersioning(b -> b.bucket(bucket).versioningConfiguration(v -> v.status(BucketVersioningStatus.ENABLED)));
        single(); responseRecordingLoss(); controlledWrite(); multipart();
        record("required_security_and_deletion", "BLOCKED", Map.of("reason", "PLATFORM_SAFETY_SCOPE_REDUCTION", "requestsExecuted", 0));
        S3Probe.check(decisionGet.get() == 0, "확정 판단 중 전체 GET을 사용했습니다.");
    }
    void single() throws Exception {
        byte[] first = S3Probe.bytes(32768, 151), changed = S3Probe.bytes(32768, 152);
        String key = "incoming/attempt-1/single";
        var issued = transfer("single", key, first);
        var uploaded = put(sign(key, first), first);
        var decision = confirm(issued, uploaded.versionId(), b64(first), "SINGLE_SHA256");
        S3Probe.check("CONFIRMED".equals(decision.status()), "단일 결과 고정 실패");
        // 다른 내용은 새로운 정상 허가로 업로드한다. 기존 checksum 서명을 우회하지 않는다.
        var newer = put(sign(key, changed), changed);
        var latest = head(key, null); var pinned = head(key, decision.pin().versionId());
        verifyDiagnostic(key, decision.pin().versionId(), first);
        S3Probe.check(!uploaded.versionId().equals(newer.versionId()) && latest.versionId().equals(newer.versionId()) && pinned.checksum().equals(b64(first)), "버전 고정 결과 불일치");
        record("single_response_version_pin", "PASS", Map.of("uploadVersionId", uploaded.versionId(), "newAuthorizedVersionId", newer.versionId(),
                "pinnedHead", headMap(pinned), "latestHead", headMap(latest), "pinnedDiagnosticSha256", S3Probe.sha(first),
                "model", decision.status(), "sameOldUrlDifferentBytesTested", false));
    }
    void responseRecordingLoss() throws Exception {
        byte[] data = S3Probe.bytes(16384, 153); String key = "incoming/attempt-1/retry";
        var issued = transfer("retry", key, data); var url = sign(key, data);
        var lost = put(url, data);
        var held = model.confirm(issued, issued, null, null, b64(data), "SINGLE_SHA256");
        S3Probe.check("HELD".equals(held.status()), "응답 불명확 결과가 확정됐습니다.");
        var retry = put(url, data); var confirmed = confirm(issued, retry.versionId(), b64(data), "SINGLE_SHA256");
        var again = put(url, data); var repeated = confirm(issued, again.versionId(), b64(data), "SINGLE_SHA256");
        S3Probe.check("ALREADY_CONFIRMED".equals(repeated.status()) && repeated.pin().versionId().equals(confirmed.pin().versionId()), "멱등 결과가 바뀌었습니다.");
        verifyDiagnostic(key, confirmed.pin().versionId(), data);
        var other = model.lookup(issued.id(), new PinModel.Binding(2, 1, binding.fingerprint()));
        S3Probe.check("HELD".equals(other.status()), "다른 Attempt가 결과를 조회했습니다.");
        record("response_recording_loss_and_retry", "PASS_APPLICATION_DOUBLE", Map.of("lostActualVersionNotSelected", !lost.versionId().equals(confirmed.pin().versionId()),
                "missingResponseDecision", held.status(), "firstConfirmedVersion", confirmed.pin().versionId(), "retryActualVersion", again.versionId(),
                "retryDecision", repeated.status(), "pinnedVersionAfterRetry", repeated.pin().versionId(), "otherOwnerDecision", other.status(), "tcpLossInjected", false));
    }
    void controlledWrite() throws Exception {
        byte[] first = S3Probe.bytes(8192, 154), changed = S3Probe.bytes(8192, 155); String key = "incoming/attempt-1/controlled";
        var issued = transfer("controlled", key, first); var original = put(sign(key, first), first);
        var checked = head(key, original.versionId()); var normalNewGrant = sign(key, changed);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var latch = new CountDownLatch(1);
            var newWrite = executor.submit(() -> { latch.await(); return put(normalNewGrant, changed); });
            latch.countDown(); var newer = newWrite.get();
            var decision = model.confirm(issued, issued, original.versionId(), checked, b64(first), "SINGLE_SHA256");
            S3Probe.check("CONFIRMED".equals(decision.status()), "제어된 덮어쓰기 이후 고정 실패");
            verifyDiagnostic(key, decision.pin().versionId(), first);
            record("normal_write_between_head_and_model_confirm", "PASS_CONTROLLED_ORDER", Map.of("schedule", "HEAD_V1_THEN_AUTHORIZED_WRITE_V2_THEN_MODEL_CONFIRM_V1",
                    "originalVersion", original.versionId(), "newerVersion", newer.versionId(), "modelPinnedVersion", decision.pin().versionId(),
                    "pinnedDiagnosticSha256", S3Probe.sha(first), "uncontrolledConcurrencyTested", false));
        }
    }
    void multipart() throws Exception {
        String key = "incoming/attempt-1/multipart";
        byte[] a = S3Probe.bytes(5 * 1024 * 1024, 156), b = S3Probe.bytes(1024 * 1024, 157);
        byte[] full = join(a, b); var issued = transfer("multipart", key, full);
        String id = server.createMultipartUpload(r -> r.bucket(bucket).key(key).checksumAlgorithm(ChecksumAlgorithm.SHA256).checksumType(ChecksumType.COMPOSITE)).uploadId();
        var one = presigner.presignUploadPart(r -> r.signatureDuration(Duration.ofSeconds(30)).uploadPartRequest(p -> p.bucket(bucket).key(key).uploadId(id).partNumber(1).checksumSHA256(b64(a))));
        var two = presigner.presignUploadPart(r -> r.signatureDuration(Duration.ofSeconds(30)).uploadPartRequest(p -> p.bucket(bucket).key(key).uploadId(id).partNumber(2).checksumSHA256(b64(b))));
        var part1 = part(one, a); var part1Retry = part(one, a); var part2 = part(two, b);
        var parts = List.of(new PinModel.PartRecord(1, a.length, b64(a), part1Retry.etag()), new PinModel.PartRecord(2, b.length, b64(b), part2.etag()));
        var manifest = new PinModel.Manifest(issued, id, parts);
        var storage = server.listParts(r -> r.bucket(bucket).key(key).uploadId(id)).parts().stream()
                .map(p -> new PinModel.PartRecord(p.partNumber(), p.size(), p.checksumSHA256(), p.eTag())).toList();
        boolean valid = PinModel.validManifest(manifest, manifest, storage);
        if (!valid) { record("multipart_storage_part_manifest", "HELD", Map.of("reason", "STORAGE_PARTS_DID_NOT_MATCH", "manifestPartCount", parts.size(), "storagePartCount", storage.size(), "diagnostic", PinModel.partDiagnostics(parts, storage))); return; }
        String composite = PinModel.composite(parts);
        var completed = server.completeMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(id).checksumType(ChecksumType.COMPOSITE).checksumSHA256(composite)
                .multipartUpload(m -> m.parts(parts.stream().map(p -> CompletedPart.builder().partNumber(p.number()).eTag(p.etag()).checksumSHA256(p.sha256()).build()).toList())));
        var decision = confirm(issued, completed.versionId(), composite, "SHA256_COMPOSITE");
        S3Probe.check("CONFIRMED".equals(decision.status()), "Multipart 버전 고정 실패");
        verifyDiagnostic(key, decision.pin().versionId(), full);
        var newer = put(sign(key, b), b);
        var retained = head(key, decision.pin().versionId()); verifyDiagnostic(key, decision.pin().versionId(), full);
        record("multipart_manifest_complete_pin", "PASS_WITH_TRUSTED_FULL_SHA_CLAIM", Map.of("parts", parts.stream().map(p -> Map.of("partNumber", p.number(), "size", p.size(), "sha256", p.sha256(), "etag", p.etag())).toList(),
                "storagePartRecordsMatched", true, "partRetrySameEtag", part1.etag().equals(part1Retry.etag()), "completeVersionId", completed.versionId(),
                "laterAuthorizedPutVersionId", newer.versionId(), "pinnedHead", headMap(retained), "claimedFullFileSha256", issued.claimedFullSha256(),
                "verifiedComposite", composite, "pinnedDiagnosticSha256", S3Probe.sha(full), "serverIndependentlyVerifiedWholeSha", false));
    }
    PinModel.Transfer transfer(String id, String key, byte[] data) { return new PinModel.Transfer(id, key, binding, data.length, b64(data)); }
    PresignedPutObjectRequest sign(String key, byte[] data) { return presigner.presignPutObject(r -> r.signatureDuration(Duration.ofSeconds(30)).putObjectRequest(p -> p.bucket(bucket).key(key).checksumSHA256(b64(data)))); }
    Upload put(PresignedPutObjectRequest request, byte[] data) throws Exception { return send(request.url().toURI(), request.signedHeaders(), data); }
    Upload part(PresignedUploadPartRequest request, byte[] data) throws Exception { return send(request.url().toURI(), request.signedHeaders(), data); }
    synchronized Upload send(URI uri, Map<String, List<String>> headers, byte[] data) throws Exception {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15));
        headers.forEach((k, values) -> { if (!k.equalsIgnoreCase("host")) values.forEach(value -> request.header(k, value)); });
        logicalUploadBytes += data.length;
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request.PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.discarding());
            S3Probe.check(response.statusCode() == 200, "정상 허가 업로드 실패");
            return new Upload(response.statusCode(), response.headers().firstValue("x-amz-version-id").orElse(null), response.headers().firstValue("etag").orElse(null));
        }
    }
    PinModel.Head head(String key, String version) {
        var h = server.headObject(r -> r.bucket(bucket).key(key).versionId(version).checksumMode(ChecksumMode.ENABLED));
        return new PinModel.Head(h.versionId(), h.contentLength(), h.checksumSHA256());
    }
    PinModel.Decision confirm(PinModel.Transfer issued, String version, String checksum, String kind) {
        return model.confirm(issued, issued, version, version == null ? null : head(issued.key(), version), checksum, kind);
    }
    void verifyDiagnostic(String key, String version, byte[] expected) throws Exception {
        diagnostic.set(true);
        try {
            byte[] actual = server.getObjectAsBytes(r -> r.bucket(bucket).key(key).versionId(version)).asByteArray();
            S3Probe.check(S3Probe.sha(expected).equals(S3Probe.sha(actual)), "진단용 버전 GET SHA 불일치");
        } finally { diagnostic.set(false); }
    }
    static Map<String, Object> headMap(PinModel.Head h) { return Map.of("versionId", h.versionId(), "size", h.size(), "checksum", h.checksum()); }
    static String b64(byte[] bytes) { try { return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)); } catch (Exception failure) { throw new IllegalStateException("SHA256 계산 실패", failure); } }
    static byte[] join(byte[] a, byte[] b) { byte[] result = new byte[a.length + b.length]; System.arraycopy(a, 0, result, 0, a.length); System.arraycopy(b, 0, result, a.length, b.length); return result; }
    void record(String name, String status, Map<String, ?> extra) throws Exception { var item = new LinkedHashMap<String, Object>(); item.put("case", name); item.put("status", status); item.putAll(extra); cases.add(item); save(); }
    void save() throws Exception { Files.writeString(output, S3Probe.json(Map.of("scope", "NORMAL_AUTHORIZED_FUNCTIONAL_PATHS_WITH_PURE_MODEL_NO_DATABASE", "cases", cases,
            "logicalClientBodyBytes", logicalUploadBytes, "serverDecisionGetRequests", decisionGet.get(), "testDiagnosticGetRequests", diagnosticGet.get(),
            "requestChecksumCalculation", "WHEN_REQUIRED", "responseChecksumValidation", "WHEN_REQUIRED", "automaticSdkRetries", 0))); }
}
