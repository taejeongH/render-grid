package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.domain.output.dto.ResultTransferVerifyRequest;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.common.exception.BusinessException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import static org.junit.jupiter.api.Assertions.*;

class ResultTransferVerifyEvidenceTest {
    private static final String CLAIM = "a".repeat(64);
    private static final String CHECKSUM = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(CLAIM));
    private static HeadObjectResponse valid() {
        var builder = HeadObjectResponse.builder().versionId("v1").contentLength(68L).checksumType("FULL_OBJECT").checksumSHA256(CHECKSUM);
        builder.sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build());
        return builder.build();
    }
    private static HeadObjectResponse failedHttp() {
        var builder = valid().toBuilder(); builder.sdkHttpResponse(SdkHttpResponse.builder().statusCode(404).build());
        return builder.build();
    }
    private ResultTransfer transfer() {
        return new ResultTransfer(UUID.randomUUID(), 1, 2, 1, "b".repeat(64), ResultTransfer.Purpose.NORMAL,
                "bucket", "key", 68, "PNG", CLAIM, Instant.now());
    }
    @Test void requiresExactVersionFullObjectSizeAndVerifiedSha() {
        assertTrue(ResultTransferVerifyService.matchesEvidence(transfer(), "v1", valid()));
    }
    @Test void missingTypeRequiresServerAuthorizedSinglePutProvenance() {
        var head = valid().toBuilder().checksumType((String)null).build();
        var transfer = transfer();
        assertFalse(ResultTransferVerifyService.matchesEvidence(transfer, "v1", head));
        transfer.recordPutAuthorization("b".repeat(64), Instant.now().plusSeconds(60), Instant.now());
        assertTrue(ResultTransferVerifyService.matchesEvidence(transfer, "v1", head));
        assertFalse(ResultTransferVerifyService.matchesEvidence(transfer, "v1", head.toBuilder().checksumType("").build()));
        assertFalse(ResultTransferVerifyService.matchesEvidence(transfer, "v1", head.toBuilder().checksumType("UNKNOWN").build()));
        assertFalse(ResultTransferVerifyService.matchesEvidence(transfer, "v1", head.toBuilder().checksumType("COMPOSITE").build()));
    }
    static Stream<Arguments> invalidEvidence() {
        return Stream.of(
                Arguments.of("null response", null),
                Arguments.of("missing type", valid().toBuilder().checksumType((String)null).build()),
                Arguments.of("composite", valid().toBuilder().checksumType("COMPOSITE").build()),
                Arguments.of("wrong size", valid().toBuilder().contentLength(67L).build()),
                Arguments.of("missing version", valid().toBuilder().versionId((String)null).build()),
                Arguments.of("wrong version", valid().toBuilder().versionId("other").build()),
                Arguments.of("missing checksum", valid().toBuilder().checksumSHA256((String)null).metadata(Map.of("sha256", CLAIM)).eTag(CLAIM).build()),
                Arguments.of("invalid base64", valid().toBuilder().checksumSHA256("not-base64!").build()),
                Arguments.of("short digest", valid().toBuilder().checksumSHA256("YWJj").build()),
                Arguments.of("wrong sha", valid().toBuilder().checksumSHA256(Base64.getEncoder().encodeToString(new byte[32])).build()),
                Arguments.of("failed HTTP", failedHttp()));
    }
    @ParameterizedTest @MethodSource("invalidEvidence")
    void neverUsesMetadataEtagOrMissingEvidenceAsProof(String label, HeadObjectResponse head) {
        assertFalse(ResultTransferVerifyService.matchesEvidence(transfer(), "v1", head), label);
    }
    @Test void missingVersionIsRejectedBeforeAnyHeadCanBecomeLatest() {
        var gateway = new S3PutGateway(new S3PutProperties(true, URI.create("http://127.0.0.1:9"), "us-east-1", "bucket",
                "test-access", "test-secret", Duration.ofSeconds(30), 1024));
        try {
            for (String version : new String[]{null, "", " ", "null"}) {
                assertThrows(BusinessException.class, () -> new ResultTransferVerifyRequest(version));
                assertThrows(IllegalArgumentException.class, () -> gateway.headVersion("bucket", "key", version));
            }
        } finally { gateway.close(); }
    }
}
