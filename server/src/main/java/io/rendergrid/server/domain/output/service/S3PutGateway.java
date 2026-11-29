package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.ResultTransferPutResponse;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.ResultLocator;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

@Component
@Profile("s3-direct-test")
@ConditionalOnExpression("${rendergrid.s3-put.test-enabled:false} or ${rendergrid.s3-read.test-enabled:false}")
public class S3PutGateway {
    private final S3PutProperties s3PutProperties;
    private final S3Client s3Client;
    private final S3Presigner s3Presigner;

    public S3PutGateway(S3PutProperties s3PutProperties) {
        s3PutProperties.requireStorageAccess();
        this.s3PutProperties = s3PutProperties;
        var credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(s3PutProperties.accessKey(), s3PutProperties.secretKey()));
        var configuration = S3Configuration.builder().pathStyleAccessEnabled(true).checksumValidationEnabled(false).build();
        s3Presigner = S3Presigner.builder().credentialsProvider(credentials).region(Region.of(s3PutProperties.region()))
                .endpointOverride(s3PutProperties.endpoint()).serviceConfiguration(configuration).build();
        try {
            s3Client = S3Client.builder().credentialsProvider(credentials).region(Region.of(s3PutProperties.region()))
                    .endpointOverride(s3PutProperties.endpoint()).serviceConfiguration(configuration)
                    .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(2)).socketTimeout(Duration.ofSeconds(2)))
                    .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(5)).apiCallAttemptTimeout(Duration.ofSeconds(3)))
                    .build();
        } catch (RuntimeException | Error failure) {
            try { s3Presigner.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** 외부 저장소 I/O는 DB 트랜잭션 밖에서만 호출한다. 설정/지원 불명은 발급하지 않는다. */
    public void requireVersioning() {
        if (s3Client.getBucketVersioning(b -> b.bucket(s3PutProperties.bucket())).status() != BucketVersioningStatus.ENABLED)
            throw new BusinessException(OutputErrorCode.RESULT_TRANSFER_UNAVAILABLE);
    }

    /** 바이트 전송 없이 로컬 서명만 수행한다. Worker에게 PUT 이외 URL을 발급하지 않는다. */
    public ResultTransferPutResponse presign(ResultTransfer transfer) {
        var request = PutObjectRequest.builder().bucket(transfer.getBucket()).key(transfer.getObjectKey())
                .contentLength(transfer.getExpectedSize())
                .contentType("PNG".equals(transfer.getFileFormat()) ? "image/png" : "image/x-exr")
                .checksumSHA256(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(transfer.getWorkerWholeSha256()))).build();
        var signed = s3Presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(s3PutProperties.urlTtl()).putObjectRequest(request).build());
        return new ResultTransferPutResponse(transfer.getId(), "PUT", URI.create(signed.url().toString()), signed.signedHeaders(), signed.expiration());
    }

    /** Server credential로 지정한 버전만 HEAD한다. latest 대체나 본문 GET은 없다. */
    public HeadObjectResponse headVersion(String bucket, String objectKey, String versionId) {
        ResultLocator.s3(bucket, objectKey, versionId);
        return s3Client.headObject(b -> b.bucket(bucket).key(objectKey).versionId(versionId).checksumMode(ChecksumMode.ENABLED));
    }
    /** 명시한 고정 버전만 스트리밍한다. 호출자는 반환 스트림을 닫는다. */
    public ResponseInputStream<GetObjectResponse> getVersion(String bucket, String objectKey, String versionId) {
        ResultLocator.s3(bucket, objectKey, versionId);
        return s3Client.getObject(b -> b.bucket(bucket).key(objectKey).versionId(versionId));
    }

    public String targetFingerprint() {
        try {
            String target = s3PutProperties.endpoint().normalize() + "\n" + s3PutProperties.region() + "\n" + s3PutProperties.bucket();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(target.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", failure); }
    }

    @PreDestroy public void close() {
        try (S3Presigner ignoredPresigner = s3Presigner; S3Client ignoredClient = s3Client) { }
    }
}
