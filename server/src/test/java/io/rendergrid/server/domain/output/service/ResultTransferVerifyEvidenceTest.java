package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.domain.output.dto.ResultTransferVerifyRequest;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.repository.PutReceiptRepository;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import java.net.URI;
import java.time.Clock;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import static org.mockito.Mockito.*;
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
import org.junit.jupiter.params.provider.ValueSource;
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
    @ParameterizedTest
    @ValueSource(strings = {"valid", "invalid", "failure", "normal"})
    void retainsOnlyValidEvidenceAfterVerificationRollback(String mode) {
        var transfer = transfer();
        String target = "b".repeat(64);
        transfer.recordPutAuthorization(target, Instant.now().plusSeconds(60), Instant.now());
        var metadata = new ResultTransferPutRequest(transfer.getPurpose(), target, 1, "PNG", 68, CLAIM);
        var repository = mock(ResultTransferRepository.class);
        var receipts = mock(PutReceiptRepository.class);
        var owner = new PutReceiptRepository.Owner(3, 4);
        when(receipts.findOwner(1)).thenReturn(owner);
        when(repository.findById(transfer.getId())).thenReturn(Optional.of(transfer));
        when(repository.findVerificationMetadata(transfer.getId(), 2))
                .thenReturn(Optional.of(metadata)).thenReturn("normal".equals(mode) ? Optional.of(metadata) : Optional.empty());
        var putService = mock(ResultTransferPutService.class);
        var attempt = mock(TaskAttempt.class);
        when(attempt.getTaskId()).thenReturn(1L);
        when(putService.requireTransferSource(2, 5L, null, metadata)).thenReturn(attempt);
        var gateway = mock(S3PutGateway.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<S3PutGateway> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(gateway);
        when(gateway.targetFingerprint()).thenReturn(target);
        var head = "invalid".equals(mode) ? failedHttp() : valid();
        when(gateway.headVersion("bucket", "key", "v1")).thenReturn(head);
        var properties = mock(S3PutProperties.class);
        when(properties.testEnabled()).thenReturn(true);
        when(properties.bucket()).thenReturn("bucket");
        var manager = mock(PlatformTransactionManager.class);
        var initial = mock(TransactionStatus.class);
        var verification = mock(TransactionStatus.class);
        var preservation = mock(TransactionStatus.class);
        when(manager.getTransaction(any())).thenReturn(initial, verification, preservation);
        var service = new ResultTransferVerifyService(repository, putService, provider, properties,
                Clock.systemUTC(), manager, receipts);
        var failure = new IllegalStateException("보존 실패");
        if ("failure".equals(mode)) doThrow(failure).when(receipts).retain(owner, transfer, head);
        var order = inOrder(manager, gateway, receipts);
        if ("normal".equals(mode)) {
            service.verify(2, transfer.getId(), 5L, null, "v1");
            assertEquals(ResultTransfer.State.VERIFIED, transfer.getState());
            verify(manager).commit(verification);
            verify(receipts, never()).retain(any(), any(), any());
            return;
        }
        var rejected = assertThrows(BusinessException.class, () -> service.verify(2, transfer.getId(), 5L, null, "v1"));
        order.verify(manager).commit(initial);
        order.verify(gateway).headVersion("bucket", "key", "v1");
        order.verify(manager).rollback(verification);
        if ("invalid".equals(mode)) {
            verify(receipts, never()).retain(any(), any(), any());
            return;
        }
        order.verify(manager).getTransaction(any());
        order.verify(receipts).retain(owner, transfer, head);
        if ("failure".equals(mode)) {
            order.verify(manager).rollback(preservation);
            assertArrayEquals(new Throwable[]{failure}, rejected.getSuppressed());
        } else {
            order.verify(manager).commit(preservation);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void onlyUnexpectedReceiptUpdateCountsFail(int count) {
        var jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(count);
        var repository = new PutReceiptRepository(jdbcTemplate);
        var owner = new PutReceiptRepository.Owner(3, 4);
        var transfer = transfer();
        transfer.recordPutAuthorization("b".repeat(64), Instant.now().plusSeconds(60), Instant.now());
        if (count == 2) {
            var failure = assertThrows(IllegalStateException.class, () -> repository.retain(owner, transfer, valid()));
            assertEquals("단일 PUT 관측의 갱신 건수가 유효하지 않습니다.", failure.getMessage());
        } else {
            assertDoesNotThrow(() -> repository.retain(owner, transfer, valid()));
        }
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
