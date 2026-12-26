package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.ResultTransferVerifyResponse;
import io.rendergrid.server.domain.output.dto.ResultTransferVerifyRequest;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.PutReceiptRepository;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;

@Service
public class ResultTransferVerifyService {
    private final PutReceiptRepository putReceiptRepository;
    private final ResultTransferRepository resultTransferRepository;
    private final ResultTransferPutService resultTransferPutService;
    private final ObjectProvider<S3PutGateway> s3PutGatewayProvider;
    private final S3PutProperties s3PutProperties;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ResultTransferVerifyService(ResultTransferRepository resultTransferRepository, ResultTransferPutService resultTransferPutService,
            ObjectProvider<S3PutGateway> s3PutGatewayProvider, S3PutProperties s3PutProperties,
            Clock clock, PlatformTransactionManager transactionManager, PutReceiptRepository putReceiptRepository) {
        this.putReceiptRepository = putReceiptRepository;
        this.resultTransferRepository = resultTransferRepository; this.resultTransferPutService = resultTransferPutService;
        this.s3PutGatewayProvider = s3PutGatewayProvider; this.s3PutProperties = s3PutProperties;
        this.clock = clock; this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** HEAD 전후 자격을 재검사하며 외부 I/O 중에는 DB TX와 Job Lock을 유지하지 않는다. */
    @Transactional(propagation = Propagation.NEVER)
    public ResultTransferVerifyResponse verify(long attemptId, UUID transferId, Long workerId, String secret, String versionId) {
        new ResultTransferVerifyRequest(versionId);
        S3PutGateway gateway = s3PutGatewayProvider.getIfAvailable();
        if (!s3PutProperties.testEnabled() || gateway == null) throw new BusinessException(OutputErrorCode.RESULT_TRANSFER_DISABLED);
        record AuthorizedPut(ResultTransfer transfer, PutReceiptRepository.Owner owner) {}
        var authorized = transactionTemplate.execute(status -> {
            var transfer = authorizedTransfer(attemptId, transferId, workerId, secret, gateway);
            return new AuthorizedPut(transfer, putReceiptRepository.findOwner(transfer.getTaskId()));
        });
        ResultTransfer before = authorized.transfer();
        if (before.getState() == ResultTransfer.State.HELD) return response(before, "ALREADY_HELD");
        if (before.getState() == ResultTransfer.State.VERIFIED && !Objects.equals(versionId, before.getVersionId())) throw conflict();
        HeadObjectResponse head = null;
        RuntimeException failure = null;
        try { head = gateway.headVersion(before.getBucket(), before.getObjectKey(), versionId); }
        catch (RuntimeException headFailure) { failure = headFailure; }
        HeadObjectResponse observed = head;
        RuntimeException observedFailure = failure;
        ResultTransferVerifyResponse result;
        try {
            result = transactionTemplate.execute(status -> {
                ResultTransfer current = authorizedTransfer(attemptId, transferId, workerId, secret, gateway);
                if (!sameBinding(before, current)) throw conflict();
                if (current.getState() == ResultTransfer.State.HELD) return response(current, "ALREADY_HELD");
                if (current.getState() == ResultTransfer.State.VERIFIED && !Objects.equals(versionId, current.getVersionId())) throw conflict();
                if (observedFailure != null || !matchesEvidence(current, versionId, observed)) {
                    if (current.getState() == ResultTransfer.State.VERIFIED) {
                        if (observedFailure == null) throw conflict();
                        return response(current, "HEAD_UNAVAILABLE");
                    }
                    current.hold(clock.instant()); resultTransferRepository.saveAndFlush(current);
                    return response(current, observedFailure == null ? "HEAD_EVIDENCE_INVALID" : "HEAD_UNAVAILABLE");
                }
                if (current.getState() == ResultTransfer.State.VERIFIED
                        && !Objects.equals(current.getStorageChecksumType(), observed.checksumTypeAsString())) throw conflict();
                if (observed.checksumTypeAsString() == null)
                    current.recordAuthorizedPutVerification(versionId, observed.checksumSHA256(), clock.instant());
                else current.recordVerification(versionId, "SHA256", "FULL_OBJECT", observed.checksumSHA256(), clock.instant());
                resultTransferRepository.saveAndFlush(current);
                // 짧은 처리 중에도 Lease가 끝났다면 기록을 롤백한다. 기존 VERIFIED 멱등성도 유지한다.
                resultTransferPutService.requireTransferSource(attemptId, workerId, secret,
                        resultTransferRepository.findVerificationMetadata(transferId, attemptId).orElseThrow(this::conflict));
                return response(current, "VERIFIED");
        });
        } catch (RuntimeException finalFailure) {
            if (observedFailure != null && observedFailure != finalFailure) finalFailure.addSuppressed(observedFailure);
            // 재검증 트랜잭션이 종료된 뒤 삭제로 인계된 원본에만 관측을 남긴다.
            if (observedFailure == null && matchesEvidence(before, versionId, observed)
                    && (before.getState() != ResultTransfer.State.VERIFIED
                        || Objects.equals(before.getStorageChecksumType(), observed.checksumTypeAsString()))) {
                try {
                    transactionTemplate.executeWithoutResult(status ->
                            putReceiptRepository.retain(authorized.owner(), before, observed));
                } catch (RuntimeException retentionFailure) {
                    if (retentionFailure != finalFailure) finalFailure.addSuppressed(retentionFailure);
                }
            }
            throw finalFailure;
        }
        // 보류 기록을 먼저 커밋하고 원인 체인을 보존해 공통 오류 응답을 반환한다.
        if (failure != null) throw new BusinessException(OutputErrorCode.RESULT_TRANSFER_UNAVAILABLE, failure);
        return result;
    }

    private ResultTransfer authorizedTransfer(long attemptId, UUID transferId, Long workerId, String secret, S3PutGateway gateway) {
        // scalar projection은 락 대기 전에 엔티티를 1차 캐시에 넣지 않는다.
        var metadata = resultTransferRepository.findVerificationMetadata(transferId, attemptId).orElseThrow(this::conflict);
        var source = resultTransferPutService.requireTransferSource(attemptId, workerId, secret, metadata);
        ResultTransfer transfer = resultTransferRepository.findById(transferId).orElseThrow(this::conflict);
        if (transfer.getAttemptId() != attemptId || transfer.getTaskId() != source.getTaskId()
                || transfer.getPurpose() != metadata.purpose() || transfer.getExecutionRound() != metadata.executionRound()
                || !transfer.getInputFingerprint().equals(metadata.inputFingerprint())
                || !transfer.getFileFormat().equals(metadata.fileFormat()) || transfer.getExpectedSize() != metadata.fileSize()
                || !transfer.getWorkerWholeSha256().equals(metadata.sha256())
                || transfer.getUploadMode() != ResultTransfer.UploadMode.PUT || transfer.getMultipartUploadId() != null
                || transfer.getUploadAuthorizedUntil() == null || !s3PutProperties.bucket().equals(transfer.getBucket())
                || !gateway.targetFingerprint().equals(transfer.getStorageTargetFingerprint())) throw conflict();
        return transfer;
    }

    static boolean matchesEvidence(ResultTransfer transfer, String requestedVersion, HeadObjectResponse head) {
        if (head == null || head.sdkHttpResponse() == null || !head.sdkHttpResponse().isSuccessful()
                || !Objects.equals(requestedVersion, head.versionId()) || head.versionId() == null
                || head.versionId().isBlank() || "null".equals(head.versionId())
                || head.contentLength() == null || head.contentLength() != transfer.getExpectedSize()
                || !("FULL_OBJECT".equals(head.checksumTypeAsString())
                    || head.checksumTypeAsString() == null && transfer.hasPutAuthorization())
                || head.checksumSHA256() == null) return false;
        try {
            byte[] verified = Base64.getDecoder().decode(head.checksumSHA256());
            return verified.length == 32 && Base64.getEncoder().encodeToString(verified).equals(head.checksumSHA256())
                    && MessageDigest.isEqual(verified, HexFormat.of().parseHex(transfer.getWorkerWholeSha256()));
        } catch (IllegalArgumentException invalidEncoding) { return false; }
    }
    private boolean sameBinding(ResultTransfer first, ResultTransfer current) {
        return first.getTaskId() == current.getTaskId() && first.getAttemptId() == current.getAttemptId()
                && first.getPurpose() == current.getPurpose() && first.getExecutionRound() == current.getExecutionRound()
                && first.getInputFingerprint().equals(current.getInputFingerprint()) && first.getBucket().equals(current.getBucket())
                && first.getObjectKey().equals(current.getObjectKey()) && first.getExpectedSize() == current.getExpectedSize()
                && first.getFileFormat().equals(current.getFileFormat()) && first.getWorkerWholeSha256().equals(current.getWorkerWholeSha256())
                && Objects.equals(first.getStorageTargetFingerprint(), current.getStorageTargetFingerprint());
    }
    private ResultTransferVerifyResponse response(ResultTransfer transfer, String reason) {
        return new ResultTransferVerifyResponse(transfer.getId(), transfer.getState(), transfer.getVersionId(), reason);
    }
    private BusinessException conflict() { return new BusinessException(OutputErrorCode.OUTPUT_CONFLICT); }
}
