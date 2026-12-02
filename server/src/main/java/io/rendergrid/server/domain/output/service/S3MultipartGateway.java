package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.MultipartTransferResponse.PartUrl;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.net.URI;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.ChecksumType;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

/** 서버 제어 요청은 자동 재시도하지 않는다. 결과 불명은 서비스의 영속 보류로 넘긴다. */
@Component @Profile("s3-direct-test")
@ConditionalOnProperty(name="rendergrid.s3-put.test-enabled",havingValue="true")
public class S3MultipartGateway {
    private final S3Client s3Client;
    private final S3Presigner s3Presigner;
    private final S3PutProperties s3PutProperties;
    public S3MultipartGateway(S3PutProperties s3PutProperties) {
        s3PutProperties.requireStorageAccess();this.s3PutProperties=s3PutProperties;
        var credentials=StaticCredentialsProvider.create(AwsBasicCredentials.create(s3PutProperties.accessKey(),s3PutProperties.secretKey()));
        var configuration=S3Configuration.builder().pathStyleAccessEnabled(true).checksumValidationEnabled(false).build();
        s3Presigner=S3Presigner.builder().credentialsProvider(credentials).region(Region.of(s3PutProperties.region())).endpointOverride(s3PutProperties.endpoint()).serviceConfiguration(configuration).build();
        try{s3Client=S3Client.builder().credentialsProvider(credentials).region(Region.of(s3PutProperties.region())).endpointOverride(s3PutProperties.endpoint()).serviceConfiguration(configuration)
                .httpClientBuilder(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(2)).socketTimeout(Duration.ofSeconds(2)))
                .overrideConfiguration(c->c.apiCallTimeout(Duration.ofSeconds(5)).apiCallAttemptTimeout(Duration.ofSeconds(3)).retryPolicy(RetryPolicy.none())).build();}
        catch(RuntimeException | Error failure){try{s3Presigner.close();}catch(RuntimeException | Error cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
    public String create(ResultTransfer transfer) {
        return s3Client.createMultipartUpload(b->b.bucket(transfer.getBucket()).key(transfer.getObjectKey())
            .contentType("PNG".equals(transfer.getFileFormat())?"image/png":"image/x-exr")
            .checksumAlgorithm(ChecksumAlgorithm.SHA256).checksumType(ChecksumType.COMPOSITE)).uploadId();
    }
    public PartUrl partUrl(ResultTransfer transfer,MultipartTransferRequest.Part part) {
        var request=UploadPartRequest.builder().bucket(transfer.getBucket()).key(transfer.getObjectKey()).uploadId(transfer.getMultipartUploadId())
            .partNumber(part.partNumber()).contentLength(part.size()).checksumSHA256(MultipartEvidence.base64(part.sha256())).build();
        var signed=s3Presigner.presignUploadPart(UploadPartPresignRequest.builder().signatureDuration(s3PutProperties.urlTtl()).uploadPartRequest(request).build());
        return new PartUrl(part.partNumber(),part.size(),part.sha256(),URI.create(signed.url().toString()),signed.signedHeaders(),signed.expiration());
    }
    public ListPartsResponse list(ResultTransfer transfer) {
        return s3Client.listParts(b->b.bucket(transfer.getBucket()).key(transfer.getObjectKey()).uploadId(transfer.getMultipartUploadId()).maxParts(1000));
    }
    public CompleteMultipartUploadResponse complete(ResultTransfer transfer,MultipartTransferRequest plan,MultipartCompletionRequest manifest) {
        var parts=manifest.parts().stream().map(p->CompletedPart.builder().partNumber(p.partNumber()).eTag(p.etag())
            .checksumSHA256(MultipartEvidence.base64(p.sha256())).build()).toList();
        return s3Client.completeMultipartUpload(b->b.bucket(transfer.getBucket()).key(transfer.getObjectKey()).uploadId(transfer.getMultipartUploadId())
            .checksumType(ChecksumType.COMPOSITE).checksumSHA256(MultipartEvidence.composite(plan)).multipartUpload(m->m.parts(parts)));
    }
    public void abort(ResultTransfer transfer) {
        s3Client.abortMultipartUpload(b->b.bucket(transfer.getBucket()).key(transfer.getObjectKey()).uploadId(transfer.getMultipartUploadId()));
    }
    @PreDestroy public void close(){
        try{s3Client.close();}catch(RuntimeException | Error failure){try{s3Presigner.close();}catch(RuntimeException | Error cleanup){failure.addSuppressed(cleanup);}throw failure;}
        s3Presigner.close();
    }
}
