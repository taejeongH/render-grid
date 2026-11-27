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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

/** 독립 S3 기능 검증이다. URL·자격증명·외부 예외 원문을 증거에 넣지 않는다. */
public final class S3Probe {
    private final List<Map<String, Object>> findings = new ArrayList<>();
    private final URI endpoint;
    private final String bucket;
    private final Path evidence;
    private final String access;
    private final String secret;
    private long logicalUploadBytes;
    private S3Client client;

    S3Probe(URI endpoint, String bucket, Path evidence, String access, String secret) {
        if (!"127.0.0.1".equals(endpoint.getHost()) || !"http".equals(endpoint.getScheme())
                || !bucket.matches("issue145-[a-f0-9]{32}")) throw new IllegalArgumentException("전용 endpoint와 버킷만 허용합니다.");
        this.endpoint = endpoint; this.bucket = bucket; this.evidence = evidence; this.access = access; this.secret = secret;
    }

    static S3Client client(URI endpoint, String access, String secret) {
        return S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(10)))
                .overrideConfiguration(ClientOverrideConfiguration.builder().retryPolicy(RetryPolicy.none())
                        .apiCallTimeout(Duration.ofSeconds(15)).build()).build();
    }

    public static void main(String[] args) throws Exception {
        var probe = new S3Probe(URI.create(args[0]), args[1], Path.of(args[2]), System.getenv("SPIKE_ACCESS"), System.getenv("SPIKE_SECRET"));
        try (var client = client(probe.endpoint, probe.access, probe.secret)) {
            probe.client = client;
            try { probe.run(); }
            catch (Exception failure) {
                probe.record("probe_interrupted", "FAIL", Map.of("exceptionType", failure.getClass().getSimpleName()));
                throw failure;
            }
            finally { probe.save(); }
        }
    }

    void run() throws Exception {
        client.createBucket(b -> b.bucket(bucket));
        var headBucket = client.headBucket(b -> b.bucket(bucket));
        record("bucket_create_head", "PASS", Map.of("http", headBucket.sdkHttpResponse().statusCode()));
        basic(); signatures(); multipart(); concurrency(); checksums(); race();
        record("iam_prefix_policy", "NOT_TESTED", Map.of("reason", "PRESIGNED_KEY_BINDING_IS_NOT_IAM_PREFIX_POLICY"));
    }

    void basic() throws Exception {
        byte[] data = bytes(32768, 3);
        var put = put("basic", data);
        var head = client.headObject(b -> b.bucket(bucket).key("basic"));
        check(head.contentLength() == data.length && "local-sha".equals(head.metadata().get("evidence")), "HEAD 불일치");
        verify("basic", data);
        record("put_head_get_sha", "PASS", Map.of("bytes", data.length, "sha256", sha(data), "etag", put.eTag(), "headHttp", head.sdkHttpResponse().statusCode()));
        byte[] changed = bytes(32768, 4); put("basic", changed); verify("basic", changed);
        record("same_key_overwrite", "PASS", Map.of("immutable", false, "sha256After", sha(changed)));
        rejection("conditional_existing", () -> client.putObject(b -> b.bucket(bucket).key("basic").ifNoneMatch("*"), body(data)));
        verify("basic", changed);
        client.deleteObject(b -> b.bucket(bucket).key("basic"));
        rejection("deleted_head", () -> client.headObject(b -> b.bucket(bucket).key("basic")));
    }

    void signatures() throws Exception {
        byte[] data = bytes(4096, 5);
        try (var presigner = S3Presigner.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret))).build()) {
            var signed = presigner.presignPutObject(PutObjectPresignRequest.builder().signatureDuration(Duration.ofSeconds(2))
                    .putObjectRequest(b -> b.bucket(bucket).key("presigned")).build());
            var request = HttpRequest.newBuilder(signed.url().toURI()).timeout(Duration.ofSeconds(10));
            signed.signedHeaders().forEach((key, values) -> { if (!key.equalsIgnoreCase("host")) values.forEach(value -> request.header(key, value)); });
            int code = HttpClient.newHttpClient().send(request.PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            logicalUploadBytes += data.length; check(code == 200, "서명 PUT 실패"); verify("presigned", data);
            record("presigned_put", "PASS", Map.of("http", code, "sha256", sha(data)));
            URI altered = URI.create(signed.url().toString().replace("/presigned?", "/different-key?"));
            logicalUploadBytes += data.length;
            int alteredCode = HttpClient.newHttpClient().send(HttpRequest.newBuilder(altered).timeout(Duration.ofSeconds(10))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            record("presigned_key_tamper", alteredCode >= 400 ? "PASS" : "FAIL", Map.of("http", alteredCode));
            Thread.sleep(3100);
            logicalUploadBytes += data.length;
            int expired = HttpClient.newHttpClient().send(request.PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            record("presigned_expired", expired >= 400 ? "PASS" : "FAIL", Map.of("http", expired));
        }
        try (var wrong = client(endpoint, access, secret + "invalid")) {
            rejection("wrong_secret", () -> wrong.headObject(b -> b.bucket(bucket).key("presigned")));
        }
        try (var readOnly = client(endpoint, System.getenv("SPIKE_READ_ACCESS"), System.getenv("SPIKE_READ_SECRET"))) {
            readOnly.headObject(b -> b.bucket(bucket).key("presigned"));
            rejection("readonly_write", () -> readOnly.putObject(b -> b.bucket(bucket).key("not-allowed"), body(data)));
        }
    }

    void multipart() throws Exception {
        String key = "multipart";
        String upload = client.createMultipartUpload(b -> b.bucket(bucket).key(key)).uploadId();
        byte[] first = bytes(5 * 1024 * 1024, 7), finalPart = bytes(1024 * 1024, 8);
        var part1 = upload(key, upload, 1, first);
        try (var wrong = client(endpoint, access, secret + "invalid")) {
            rejection("multipart_part_auth_failure", () -> wrong.uploadPart(b -> b.bucket(bucket).key(key).uploadId(upload).partNumber(2), body(finalPart)));
        }
        first[0] ^= 1;
        var retried = upload(key, upload, 1, first);
        var part2 = upload(key, upload, 2, finalPart);
        var result = client.completeMultipartUpload(b -> b.bucket(bucket).key(key).uploadId(upload)
                .multipartUpload(m -> m.parts(CompletedPart.builder().partNumber(1).eTag(retried.eTag()).build(), CompletedPart.builder().partNumber(2).eTag(part2.eTag()).build())));
        byte[] all = new byte[first.length + finalPart.length]; System.arraycopy(first, 0, all, 0, first.length); System.arraycopy(finalPart, 0, all, first.length, finalPart.length);
        verify(key, all);
        record("multipart_complete_retry", "PASS", Map.of("bytes", all.length, "sha256", sha(all), "etag", result.eTag(), "etagIsSha256", result.eTag().replace("\"", "").equals(sha(all)), "replacedPartEtagChanged", !part1.eTag().equals(retried.eTag())));
        String aborted = client.createMultipartUpload(b -> b.bucket(bucket).key("abort")).uploadId();
        upload("abort", aborted, 1, finalPart);
        client.abortMultipartUpload(b -> b.bucket(bucket).key("abort").uploadId(aborted));
        check(client.listMultipartUploads(b -> b.bucket(bucket)).uploads().stream().noneMatch(u -> u.uploadId().equals(aborted)), "Abort 이후 목록 잔여");
        rejection("aborted_list_parts", () -> client.listParts(b -> b.bucket(bucket).key("abort").uploadId(aborted)));
        record("multipart_abort_list", "PASS", Map.of("listed", false));
    }

    void concurrency() throws Exception {
        try (var executor = Executors.newFixedThreadPool(3)) {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 3; i++) { int index = i; futures.add(executor.submit(() -> { try {
                byte[] data = bytes(8192, index); put("parallel-" + index, data); verify("parallel-" + index, data);
            } catch (Exception failure) { throw new IllegalStateException("병렬 작은 객체 검증 실패", failure); } })); }
            for (var future : futures) future.get();
        }
        record("parallel_three", "PASS", Map.of("objects", 3));
        try (var executor = Executors.newFixedThreadPool(2)) {
            var latch = new CountDownLatch(1); var futures = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++) futures.add(executor.submit(() -> { latch.await(); try {
                return client.putObject(b -> b.bucket(bucket).key("conditional-race").ifNoneMatch("*"), body(bytes(1024, 12))).sdkHttpResponse().statusCode();
            } catch (S3Exception failure) { return failure.statusCode(); } }));
            latch.countDown(); List<Integer> codes = List.of(futures.get(0).get(), futures.get(1).get());
            record("conditional_create_race", codes.stream().filter(c -> c == 200).count() == 1 && codes.contains(412) ? "PASS" : "FAIL", Map.of("http", codes));
        }
    }

    void checksums() throws Exception {
        byte[] data = bytes(4096, 11); String hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(data));
        var result = client.putObject(b -> b.bucket(bucket).key("checksum").checksumSHA256(hash), body(data)); verify("checksum", data);
        var head = client.headObject(b -> b.bucket(bucket).key("checksum").checksumMode(ChecksumMode.ENABLED));
        record("checksum_correct", "PASS", Map.of("http", result.sdkHttpResponse().statusCode(), "responseSha256Present", result.checksumSHA256() != null, "headSha256Present", head.checksumSHA256() != null));
        rejection("checksum_wrong", () -> client.putObject(b -> b.bucket(bucket).key("checksum-wrong").checksumSHA256(Base64.getEncoder().encodeToString(new byte[32])), body(data)));
    }

    void race() throws Exception {
        String key = "abort-complete-race", upload = client.createMultipartUpload(b -> b.bucket(bucket).key(key)).uploadId();
        byte[] data = bytes(4096, 13); var part = upload(key, upload, 1, data);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var latch = new CountDownLatch(1);
            var complete = executor.submit(() -> { latch.await(); return status(() -> client.completeMultipartUpload(b -> b.bucket(bucket).key(key).uploadId(upload).multipartUpload(m -> m.parts(CompletedPart.builder().partNumber(1).eTag(part.eTag()).build())))); });
            var abort = executor.submit(() -> { latch.await(); return status(() -> client.abortMultipartUpload(b -> b.bucket(bucket).key(key).uploadId(upload))); });
            latch.countDown(); int completed = complete.get(), aborted = abort.get();
            boolean exists; try { verify(key, data); exists = true; } catch (NoSuchKeyException failure) { exists = false; }
            record("abort_complete_race", "OBSERVED", Map.of("completeHttp", completed, "abortHttp", aborted, "getExists", exists,
                    "listed", client.listMultipartUploads(b -> b.bucket(bucket)).uploads().stream().anyMatch(u -> u.uploadId().equals(upload))));
        }
    }

    int status(Callable<? extends AwsResponse> action) throws Exception {
        try { return action.call().sdkHttpResponse().statusCode(); } catch (S3Exception failure) { return failure.statusCode(); }
    }
    synchronized RequestBody body(byte[] data) { logicalUploadBytes += data.length; return RequestBody.fromBytes(data); }
    PutObjectResponse put(String key, byte[] data) { return client.putObject(b -> b.bucket(bucket).key(key).metadata(Map.of("evidence", "local-sha")), body(data)); }
    UploadPartResponse upload(String key, String id, int number, byte[] data) { return client.uploadPart(b -> b.bucket(bucket).key(key).uploadId(id).partNumber(number), body(data)); }
    void verify(String key, byte[] expected) throws Exception { ResponseBytes<GetObjectResponse> actual = client.getObjectAsBytes(b -> b.bucket(bucket).key(key)); check(sha(expected).equals(sha(actual.asByteArray())), "GET SHA 불일치"); }
    void rejection(String name, Callable<?> action) throws Exception {
        try { action.call(); record(name, "FAIL", Map.of("accepted", true)); }
        catch (S3Exception failure) { String code = failure.awsErrorDetails() == null ? null : failure.awsErrorDetails().errorCode(); record(name, failure.statusCode() >= 400 && failure.statusCode() < 500 ? "PASS" : "FAIL", Map.of("http", failure.statusCode(), "errorCode", safeCode(code))); }
    }
    static String safeCode(String code) { return code == null ? "UNKNOWN" : code.matches("[A-Za-z0-9_]+") ? code : "REDACTED"; }
    void record(String name, String status, Map<String, ?> fields) throws Exception { var item = new LinkedHashMap<String, Object>(); item.put("case", name); item.put("status", status); item.putAll(fields); findings.add(item); save(); }
    void save() throws Exception { Files.writeString(evidence, json(Map.of("sdk", "2.59.10", "automaticSdkRetries", 0, "logicalClientBodyBytes", logicalUploadBytes, "cases", findings))); }
    static byte[] bytes(int size, int seed) { byte[] data = new byte[size]; new Random(seed).nextBytes(data); return data; }
    static String sha(byte[] data) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
    static void check(boolean valid, String message) { if (!valid) throw new IllegalStateException(message); }
    static String json(Object value) {
        if (value instanceof Map<?, ?> map) return "{" + String.join(",", map.entrySet().stream().map(e -> json(e.getKey().toString()) + ":" + json(e.getValue())).toList()) + "}";
        if (value instanceof List<?> list) return "[" + String.join(",", list.stream().map(S3Probe::json).toList()) + "]";
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        return "\"" + value.toString().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
    }
}
