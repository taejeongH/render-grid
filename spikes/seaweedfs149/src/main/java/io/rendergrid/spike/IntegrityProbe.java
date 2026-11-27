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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.*;

/** 무결성·identity의 실제 관측과 작은 경로 비용을 분리한다. 운영 통합은 하지 않는다. */
public final class IntegrityProbe {
    final List<Map<String, Object>> cases = new ArrayList<>();
    final List<Map<String, Object>> costs = new ArrayList<>();
    final List<Map<String, Object>> requestHeaders = Collections.synchronizedList(new ArrayList<>());
    final URI endpoint;
    final String bucket;
    final Path output;
    S3Client server, worker;
    S3Presigner presigner;
    long logicalUploadBytes;

    IntegrityProbe(URI endpoint, String bucket, Path output) {
        if (!"127.0.0.1".equals(endpoint.getHost()) || !bucket.matches("issue149-[a-f0-9]{32}")) throw new IllegalArgumentException("전용 loopback 버킷만 허용합니다.");
        this.endpoint = endpoint; this.bucket = bucket; this.output = output;
    }
    public static void main(String[] args) throws Exception {
        var probe = new IntegrityProbe(URI.create(args[0]), args[1], Path.of(args[2]));
        try (var server = probe.client(System.getenv("SPIKE_ACCESS"), System.getenv("SPIKE_SECRET"));
             var worker = probe.client(System.getenv("SPIKE_WORKER_ACCESS"), System.getenv("SPIKE_WORKER_SECRET"));
             var presigner = S3Presigner.builder().endpointOverride(probe.endpoint).region(Region.US_EAST_1)
                     .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                     .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(System.getenv("SPIKE_ACCESS"), System.getenv("SPIKE_SECRET")))).build()) {
            probe.server = server; probe.worker = worker; probe.presigner = presigner;
            try { probe.run(); }
            catch (Exception failure) { probe.record("probe_interrupted", "FAIL", Map.of("type", failure.getClass().getSimpleName())); throw failure; }
            finally { probe.save(); }
        }
    }
    S3Client client(String access, String secret) {
        return S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED).responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(15)))
                .overrideConfiguration(ClientOverrideConfiguration.builder().retryPolicy(RetryPolicy.none()).apiCallTimeout(Duration.ofSeconds(20))
                        .addExecutionInterceptor(new ExecutionInterceptor() {
                            @Override public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
                                var headers = new LinkedHashMap<String, Object>();
                                context.httpRequest().headers().forEach((key, values) -> {
                                    if (safeHeader(key)) headers.put(key.toLowerCase(), values);
                                });
                                requestHeaders.add(Map.of("operation", context.request().getClass().getSimpleName(), "headers", headers));
                            }
                        }).build()).build();
    }
    static boolean safeHeader(String name) {
        String lower = name.toLowerCase();
        return lower.startsWith("x-amz-checksum-") || List.of("x-amz-sdk-checksum-algorithm", "x-amz-trailer", "content-length", "content-encoding", "transfer-encoding").contains(lower);
    }
    void run() throws Exception {
        server.createBucket(b -> b.bucket(bucket));
        feature("single_permissions", this::singleAndPermissions);
        feature("multipart_composite_good", () -> multipart(false)); feature("multipart_composite_bad", () -> multipart(true));
        feature("full_sha_good", () -> fullSha(false)); feature("full_sha_bad", () -> fullSha(true));
        feature("presigned_multipart", this::presignedMultipart); feature("copies", this::copies); feature("versions", this::versions);
        comparison();
    }
    void feature(String name, Checked action) throws Exception { try { action.run(); } catch (S3Exception failure) { record(name, "UNSUPPORTED_OR_ERROR", error(failure)); } }
    @FunctionalInterface interface Checked { void run() throws Exception; }
    void singleAndPermissions() throws Exception {
        byte[] data = S3Probe.bytes(32768, 149);
        worker.putObject(b -> b.bucket(bucket).key("incoming/credential").checksumSHA256(b64(data)), body(data));
        record("worker_incoming_write", "PASS", Map.of("bytes", data.length));
        rejected("worker_final_write", () -> worker.putObject(b -> b.bucket(bucket).key("final/forbidden"), body(data)));
        rejected("worker_other_prefix", () -> worker.putObject(b -> b.bucket(bucket).key("other/forbidden"), body(data)));
        rejected("single_bad_sha256", () -> server.putObject(b -> b.bucket(bucket).key("incoming/bad").checksumSHA256(b64(new byte[1])), body(data)));
        server.putObject(b -> b.bucket(bucket).key("incoming/metadata-lie").metadata(Map.of("sha256", "deliberately-false")), body(data));
        var head = head("incoming/metadata-lie");
        record("metadata_and_missing_checksum", "OBSERVED", Map.of("userMetadata", head.metadata(), "head", headFields(head), "actualSha256", S3Probe.sha(data)));
        var signed = presigner.presignPutObject(b -> b.signatureDuration(Duration.ofSeconds(30)).putObjectRequest(r -> r.bucket(bucket).key("incoming/reusable")));
        int first = send(signed.url().toURI(), signed.signedHeaders(), data);
        byte[] changed = S3Probe.bytes(32768, 150); int repeated = send(signed.url().toURI(), signed.signedHeaders(), changed);
        verify("incoming/reusable", changed);
        record("issued_put_reuse", repeated == 200 ? "MUTABLE" : "OBSERVED", Map.of("firstHttp", first, "secondHttp", repeated, "changedSha256", S3Probe.sha(changed)));
    }
    void multipart(boolean badComplete) throws Exception {
        String key = "incoming/mp-" + badComplete;
        String id = server.createMultipartUpload(b -> b.bucket(bucket).key(key).checksumAlgorithm(ChecksumAlgorithm.SHA256).checksumType(ChecksumType.COMPOSITE)).uploadId();
        byte[] first = S3Probe.bytes(5 * 1024 * 1024, 21), last = S3Probe.bytes(1024 * 1024, 22);
        if (!badComplete) rejected("multipart_bad_part_checksum", () -> server.uploadPart(b -> b.bucket(bucket).key(key).uploadId(id).partNumber(1).checksumSHA256(b64(new byte[1])), body(first)));
        var a = server.uploadPart(b -> b.bucket(bucket).key(key).uploadId(id).partNumber(1).checksumSHA256(b64(first)), body(first));
        var b = server.uploadPart(r -> r.bucket(bucket).key(key).uploadId(id).partNumber(2).checksumSHA256(b64(last)), body(last));
        String composite = composite(first, last);
        var complete = CompleteMultipartUploadRequest.builder().bucket(bucket).key(key).uploadId(id).checksumType(ChecksumType.COMPOSITE)
                .checksumSHA256(badComplete ? b64(new byte[1]) + "-2" : composite)
                .multipartUpload(m -> m.parts(CompletedPart.builder().partNumber(1).eTag(a.eTag()).checksumSHA256(b64(first)).build(), CompletedPart.builder().partNumber(2).eTag(b.eTag()).checksumSHA256(b64(last)).build())).build();
        try {
            var result = server.completeMultipartUpload(complete);
            var head = head(key); byte[] full = join(first, last); verify(key, full);
            record(badComplete ? "multipart_bad_complete" : "multipart_sha256", badComplete ? "ACCEPTED_BAD_EXPECTATION" : "OBSERVED", Map.of("http", result.sdkHttpResponse().statusCode(), "fullSha256Hex", S3Probe.sha(full), "fullSha256Base64", b64(full), "computedComposite", composite, "head", headFields(head), "responseChecksum", string(result.checksumSHA256())));
        } catch (S3Exception failure) {
            record(badComplete ? "multipart_bad_complete" : "multipart_sha256", badComplete ? "REJECTED" : "UNSUPPORTED", error(failure));
            server.abortMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(id));
        }
        if (!badComplete) {
            try {
                String fullId = server.createMultipartUpload(r -> r.bucket(bucket).key("incoming/full-sha-probe").checksumAlgorithm(ChecksumAlgorithm.SHA256).checksumType(ChecksumType.FULL_OBJECT)).uploadId();
                record("sha256_full_object_type_create", "ACCEPTED_CREATE_ONLY", Map.of("awsPortable", false));
                server.abortMultipartUpload(r -> r.bucket(bucket).key("incoming/full-sha-probe").uploadId(fullId));
            } catch (S3Exception failure) { record("sha256_full_object_type_create", "UNSUPPORTED", error(failure)); }
        }
    }
    void presignedMultipart() throws Exception {
        String key = "incoming/presigned-mp", id = server.createMultipartUpload(b -> b.bucket(bucket).key(key).checksumAlgorithm(ChecksumAlgorithm.SHA256).checksumType(ChecksumType.COMPOSITE)).uploadId();
        byte[] first = S3Probe.bytes(5 * 1024 * 1024, 31), last = S3Probe.bytes(1024 * 1024, 32);
        var signed = presigner.presignUploadPart(UploadPartPresignRequest.builder().signatureDuration(Duration.ofSeconds(30)).uploadPartRequest(b -> b.bucket(bucket).key(key).uploadId(id).partNumber(1).checksumSHA256(b64(first))).build());
        record("presigned_part_signed_header_names", "OBSERVED", Map.of("names", signed.signedHeaders().keySet().stream().sorted().toList()));
        int good = send(signed.url().toURI(), signed.signedHeaders(), first);
        int reused = send(signed.url().toURI(), signed.signedHeaders(), first);
        var missing = new LinkedHashMap<>(signed.signedHeaders()); missing.keySet().removeIf(k -> k.toLowerCase().startsWith("x-amz-checksum"));
        int missingCode = send(signed.url().toURI(), missing, first);
        var altered = new LinkedHashMap<>(signed.signedHeaders()); altered.put("x-amz-checksum-sha256", List.of(b64(new byte[1])));
        int alteredCode = send(signed.url().toURI(), altered, first);
        String url = signed.url().toString();
        int keyCode = send(URI.create(url.replace("/presigned-mp?", "/different?")), signed.signedHeaders(), first);
        int partCode = send(URI.create(url.replace("partNumber=1", "partNumber=2")), signed.signedHeaders(), first);
        int idCode = send(URI.create(url.replaceFirst("uploadId=[^&]+", "uploadId=invalid")), signed.signedHeaders(), first);
        check(good == 200 && reused == 200, "유효 part 서명 실패");
        var parts = server.listParts(b -> b.bucket(bucket).key(key).uploadId(id)).parts();
        var part2 = server.uploadPart(b -> b.bucket(bucket).key(key).uploadId(id).partNumber(2).checksumSHA256(b64(last)), body(last));
        server.completeMultipartUpload(b -> b.bucket(bucket).key(key).uploadId(id).checksumType(ChecksumType.COMPOSITE).checksumSHA256(composite(first, last))
                .multipartUpload(m -> m.parts(CompletedPart.builder().partNumber(1).eTag(parts.getFirst().eTag()).checksumSHA256(b64(first)).build(), CompletedPart.builder().partNumber(2).eTag(part2.eTag()).checksumSHA256(b64(last)).build())));
        int afterComplete = send(signed.url().toURI(), signed.signedHeaders(), first); verify(key, join(first, last));
        record("presigned_part_scope_and_complete", "OBSERVED", Map.of("good", good, "reused", reused, "missingChecksum", missingCode, "changedChecksum", alteredCode, "changedKey", keyCode, "changedPart", partCode, "changedUploadId", idCode, "afterComplete", afterComplete));
        String aborted = server.createMultipartUpload(b -> b.bucket(bucket).key("incoming/abort-url")).uploadId();
        var abortUrl = presigner.presignUploadPart(b -> b.signatureDuration(Duration.ofSeconds(2)).uploadPartRequest(r -> r.bucket(bucket).key("incoming/abort-url").uploadId(aborted).partNumber(1)));
        server.abortMultipartUpload(b -> b.bucket(bucket).key("incoming/abort-url").uploadId(aborted));
        int afterAbort = send(abortUrl.url().toURI(), abortUrl.signedHeaders(), last);
        String expiring = server.createMultipartUpload(b -> b.bucket(bucket).key("incoming/expiry-url")).uploadId();
        var expiryUrl = presigner.presignUploadPart(b -> b.signatureDuration(Duration.ofSeconds(2)).uploadPartRequest(r -> r.bucket(bucket).key("incoming/expiry-url").uploadId(expiring).partNumber(1)));
        Thread.sleep(3100); int expired = send(expiryUrl.url().toURI(), expiryUrl.signedHeaders(), last);
        server.abortMultipartUpload(b -> b.bucket(bucket).key("incoming/expiry-url").uploadId(expiring));
        record("presigned_part_abort_expiry", "OBSERVED", Map.of("afterAbort", afterAbort, "expiredWithoutAbort", expired, "expiryIndependentOfAbort", true));
    }
    void fullSha(boolean incorrect) throws Exception {
        String key = "incoming/full-object-" + incorrect;
        String id = server.createMultipartUpload(b -> b.bucket(bucket).key(key).checksumAlgorithm(ChecksumAlgorithm.SHA256).checksumType(ChecksumType.FULL_OBJECT)).uploadId();
        byte[] a = S3Probe.bytes(5 * 1024 * 1024, 71), b = S3Probe.bytes(1024 * 1024, 72);
        var first = server.uploadPart(r -> r.bucket(bucket).key(key).uploadId(id).partNumber(1).checksumSHA256(b64(a)), body(a));
        var last = server.uploadPart(r -> r.bucket(bucket).key(key).uploadId(id).partNumber(2).checksumSHA256(b64(b)), body(b));
        try {
            var response = server.completeMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(id).checksumType(ChecksumType.FULL_OBJECT)
                    .checksumSHA256(incorrect ? b64(new byte[1]) : b64(join(a, b)))
                    .multipartUpload(m -> m.parts(CompletedPart.builder().partNumber(1).eTag(first.eTag()).checksumSHA256(b64(a)).build(), CompletedPart.builder().partNumber(2).eTag(last.eTag()).checksumSHA256(b64(b)).build())));
            verify(key, join(a, b));
            record("multipart_full_sha_" + incorrect, incorrect ? "ACCEPTED_BAD_EXPECTATION" : "OBSERVED_EXTENSION", Map.of("http", response.sdkHttpResponse().statusCode(), "head", headFields(head(key)), "expectedWholeShaBase64", b64(join(a, b)), "awsPortable", false));
        } catch (S3Exception failure) {
            record("multipart_full_sha_" + incorrect, incorrect ? "REJECTED" : "UNSUPPORTED", error(failure));
            server.abortMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(id));
        }
    }
    void copies() throws Exception {
        byte[] old = S3Probe.bytes(65536, 41), changed = S3Probe.bytes(65536, 42);
        var source = put("incoming/copy-source", old);
        var result = copy("incoming/copy-source", "final/copied"); verify("final/copied", old);
        record("copy_checksum", "OBSERVED", Map.of("head", headFields(head("final/copied")), "copyChecksum", string(result.copyObjectResult().checksumSHA256()), "expectedShaBase64", b64(old)));
        put("incoming/copy-source", changed); verify("final/copied", old);
        rejected("copy_source_if_match_stale", () -> server.copyObject(b -> b.bucket(bucket).key("final/stale").copySource(bucket + "/incoming/copy-source").copySourceIfMatch(source.eTag())));
        rejected("copy_destination_if_none_match", () -> server.copyObject(b -> b.bucket(bucket).key("final/copied").copySource(bucket + "/incoming/copy-source").overrideConfiguration(c -> c.putHeader("If-None-Match", "*"))));
        boolean unchanged = S3Probe.sha(server.getObjectAsBytes(b -> b.bucket(bucket).key("final/copied")).asByteArray()).equals(S3Probe.sha(old));
        rejected("worker_overwrite_final", () -> worker.putObject(b -> b.bucket(bucket).key("final/copied"), body(changed)));
        record("source_overwrite_after_copy", unchanged ? "PASS" : "FAIL", Map.of("finalUnchanged", unchanged, "duringCopyRaceTested", false));
        put("incoming/race-source", old);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var latch = new CountDownLatch(1);
            var futureCopy = executor.submit(() -> { latch.await(); try { copy("incoming/race-source", "final/race-copy"); return 200; } catch (S3Exception failure) { return failure.statusCode(); } });
            var futureWrite = executor.submit(() -> { latch.await(); return put("incoming/race-source", changed).sdkHttpResponse().statusCode(); });
            latch.countDown(); int copyCode = futureCopy.get(), putCode = futureWrite.get();
            String copiedSha = copyCode == 200 ? S3Probe.sha(server.getObjectAsBytes(b -> b.bucket(bucket).key("final/race-copy")).asByteArray()) : "ABSENT";
            record("copy_source_overwrite_race", "OBSERVED", Map.of("copyHttp", copyCode, "overwriteHttp", putCode, "copySha", copiedSha, "oldSha", S3Probe.sha(old), "newSha", S3Probe.sha(changed), "wholeKnownVersion", copiedSha.equals(S3Probe.sha(old)) || copiedSha.equals(S3Probe.sha(changed))));
        }
        try {
            copy("incoming/mp-false", "final/copied-mp");
            record("copy_multipart_checksum", "OBSERVED", Map.of("head", headFields(head("final/copied-mp"))));
        } catch (S3Exception failure) { record("copy_multipart_checksum", "UNSUPPORTED", error(failure)); }
    }
    void versions() throws Exception {
        String versionBucket = bucket + "-versions"; server.createBucket(b -> b.bucket(versionBucket));
        try {
            server.putBucketVersioning(b -> b.bucket(versionBucket).versioningConfiguration(v -> v.status(BucketVersioningStatus.ENABLED)));
            byte[] a = S3Probe.bytes(4096, 51), b = S3Probe.bytes(4096, 52);
            var first = server.putObject(r -> r.bucket(versionBucket).key("identity").checksumSHA256(b64(a)), body(a));
            var second = server.putObject(r -> r.bucket(versionBucket).key("identity").checksumSHA256(b64(b)), body(b));
            if (first.versionId() == null) { record("version_identity", "UNSUPPORTED", Map.of("reason", "NO_VERSION_ID")); return; }
            var pinnedHead = server.headObject(r -> r.bucket(versionBucket).key("identity").versionId(first.versionId()).checksumMode(ChecksumMode.ENABLED));
            byte[] pinned = server.getObjectAsBytes(r -> r.bucket(versionBucket).key("identity").versionId(first.versionId())).asByteArray();
            record("version_identity", S3Probe.sha(a).equals(S3Probe.sha(pinned)) && !first.versionId().equals(second.versionId()) ? "PASS" : "FAIL", Map.of("firstVersion", first.versionId(), "secondVersion", string(second.versionId()), "pinnedHead", headFields(pinnedHead), "pinnedSha256", S3Probe.sha(pinned)));
        } catch (S3Exception failure) { record("version_identity", "UNSUPPORTED", error(failure)); }
    }
    void comparison() throws Exception {
        byte[] data = S3Probe.bytes(16 * 1024 * 1024, 61); String expected = b64(data);
        String[] orders = {"BCA", "CAB", "ABC"};
        for (int round = 0; round < orders.length; round++) for (char path : orders[round].toCharArray()) {
            String in = "incoming/cost-" + round + path, destination = "final/cost-" + round + path;
            long start = System.nanoTime(); String workerHash = b64(data); long hashed = System.nanoTime();
            put(in, data); long uploaded = System.nanoTime();
            if (path != 'B') copy(in, destination);
            long copied = System.nanoTime(); var head = head(path == 'B' ? in : destination);
            boolean headMatches = expected.equals(head.checksumSHA256()); long headed = System.nanoTime();
            if (path == 'A') verify(destination, data);
            long got = System.nanoTime();
            costs.add(Map.ofEntries(Map.entry("round", round + 1), Map.entry("order", orders[round]), Map.entry("path", String.valueOf(path)), Map.entry("bytes", data.length),
                    Map.entry("workerHashMs", ms(start, hashed)), Map.entry("uploadMs", ms(hashed, uploaded)), Map.entry("copyMs", ms(uploaded, copied)),
                    Map.entry("headMs", ms(copied, headed)), Map.entry("getHashMs", ms(headed, got)), Map.entry("totalMs", ms(start, got)),
                    Map.entry("headWholeShaMatches", headMatches), Map.entry("getBytes", path == 'A' ? data.length : 0), Map.entry("logicalCopyBytes", path == 'B' ? 0 : data.length), Map.entry("workerShaBase64", workerHash)));
            save();
        }
    }
    PutObjectResponse put(String key, byte[] data) { return server.putObject(b -> b.bucket(bucket).key(key).checksumSHA256(b64(data)), body(data)); }
    CopyObjectResponse copy(String source, String destination) { return server.copyObject(b -> b.bucket(bucket).key(destination).copySource(bucket + "/" + source).checksumAlgorithm(ChecksumAlgorithm.SHA256)); }
    HeadObjectResponse head(String key) { return server.headObject(b -> b.bucket(bucket).key(key).checksumMode(ChecksumMode.ENABLED)); }
    static Map<String, Object> headFields(HeadObjectResponse h) { return Map.of("sha256", string(h.checksumSHA256()), "checksumType", string(h.checksumTypeAsString()), "etag", string(h.eTag()), "versionId", string(h.versionId()), "size", h.contentLength()); }
    void verify(String key, byte[] data) throws Exception { check(S3Probe.sha(data).equals(S3Probe.sha(server.getObjectAsBytes(b -> b.bucket(bucket).key(key)).asByteArray())), "진단 GET SHA 불일치"); }
    synchronized RequestBody body(byte[] data) { logicalUploadBytes += data.length; return RequestBody.fromBytes(data); }
    int send(URI url, Map<String, List<String>> headers, byte[] data) throws Exception { var b = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(15)); headers.forEach((k, v) -> { if (!k.equalsIgnoreCase("host")) v.forEach(s -> b.header(k, s)); }); logicalUploadBytes += data.length; return HttpClient.newHttpClient().send(b.PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.discarding()).statusCode(); }
    void rejected(String name, Callable<?> call) throws Exception { try { call.call(); record(name, "ACCEPTED_UNEXPECTED", Map.of()); } catch (S3Exception failure) { record(name, "REJECTED", error(failure)); } }
    static Map<String, Object> error(S3Exception f) { return Map.of("http", f.statusCode(), "code", S3Probe.safeCode(f.awsErrorDetails() == null ? null : f.awsErrorDetails().errorCode())); }
    static String string(String s) { return s == null ? "ABSENT" : s; }
    static String b64(byte[] data) { try { return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data)); } catch (Exception failure) { throw new IllegalStateException("SHA256 계산 실패", failure); } }
    static byte[] join(byte[] a, byte[] b) { byte[] result = new byte[a.length + b.length]; System.arraycopy(a, 0, result, 0, a.length); System.arraycopy(b, 0, result, a.length, b.length); return result; }
    static String composite(byte[] a, byte[] b) { return b64(join(Base64.getDecoder().decode(b64(a)), Base64.getDecoder().decode(b64(b)))) + "-2"; }
    static double ms(long a, long b) { return (b - a) / 1_000_000.0; }
    static void check(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    void record(String name, String status, Map<String, ?> extra) throws Exception { var item = new LinkedHashMap<String, Object>(); item.put("case", name); item.put("status", status); item.putAll(extra); cases.add(item); save(); }
    void save() throws Exception { Files.writeString(output, S3Probe.json(Map.of("sdk", "2.59.10", "requestChecksumCalculation", "WHEN_REQUIRED", "responseChecksumValidation", "WHEN_REQUIRED", "automaticRetries", 0, "logicalClientBodyBytes", logicalUploadBytes, "cases", cases, "costs", costs, "safeSdkRequestHeaders", requestHeaders))); }
}
