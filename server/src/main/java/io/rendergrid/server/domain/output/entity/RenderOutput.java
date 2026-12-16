package io.rendergrid.server.domain.output.entity;

import jakarta.persistence.*;
import io.rendergrid.server.domain.output.model.ResultLocator;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "render_output")
public class RenderOutput {
    @Column(name = "adopted_at")
    private Instant adoptedAt;
    @Column(name = "sha256")
    private String sha256;

    public void recordAdoption(String hash, Instant now) {
        sha256 = hash;
        adoptedAt = now;
    }
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_id", nullable = false)
    private Long taskId;

    @Column(name = "attempt_id", nullable = false)
    private Long attemptId;

    // 읽기는 backend별 Reader에 위임하며 S3 locator를 디스크 경로로 해석하지 않는다.
    @Enumerated(EnumType.STRING)
    @Column(name = "storage_backend", nullable = false)
    private ResultStorageBackend storageBackend = ResultStorageBackend.DISK;

    @Column(name = "storage_path")
    private String storagePath;

    @Column(name = "storage_bucket") private String storageBucket;
    @Column(name = "storage_object_key") private String storageObjectKey;
    @Column(name = "storage_version_id") private String storageVersionId;
    @Column(name = "result_transfer_id") private UUID resultTransferId;
    @Enumerated(EnumType.STRING)
    @Column(name = "verification_proof") private ResultTransfer.VerificationProof verificationProof;
    @Column(name = "storage_checksum_type") private String storageChecksumType;
    @Column(name = "storage_checksum_value") private String storageChecksumValue;

    @Column(name = "file_format", nullable = false)
    private String fileFormat;

    @Column(name = "file_size", nullable = false)
    private long fileSize;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public RenderOutput(
            Long taskId,
            Long attemptId,
            String storagePath,
            String fileFormat,
            long fileSize,
            Instant createdAt) {
        this.taskId = taskId;
        this.attemptId = attemptId;
        this.storagePath = storagePath;
        this.fileFormat = fileFormat;
        this.fileSize = fileSize;
        this.createdAt = createdAt;
    }

    /** 저장 모델만 구성한다. 권한 검사·Task 완료·결과 채택은 별도 최종 확정 서비스의 책임이다. */
    public static RenderOutput verifiedS3(ResultTransfer transfer, Instant now) {
        if (transfer.getState() != ResultTransfer.State.VERIFIED || !transfer.hasPutAuthorization()
                || !"SHA256".equals(transfer.getStorageChecksumAlgorithm())
                || !(transfer.getVerificationProof() == ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT
                        && transfer.getStorageChecksumType() == null
                    || transfer.getVerificationProof() == ResultTransfer.VerificationProof.STORAGE_CHECKSUM
                        && "FULL_OBJECT".equals(transfer.getStorageChecksumType()))
                || !Base64.getEncoder().encodeToString(HexFormat.of().parseHex(transfer.getWorkerWholeSha256()))
                    .equals(transfer.getStorageChecksumValue()))
            throw new IllegalArgumentException("단일 PUT 검증 근거가 있는 전송만 결과 위치로 기록할 수 있습니다.");
        ResultLocator locator = transfer.recordedLocator().orElseThrow();
        return s3Record(transfer,locator,transfer.getVerificationProof(),now);
    }

    /** 저장소 COMPOSITE를 whole SHA로 해석하지 않고 관리 Worker의 whole SHA 신뢰 출처를 별도 표시한다. */
    public static RenderOutput verifiedMultipartS3(ResultTransfer transfer,Instant now){
        MultipartEvidence.requireVerifiedNormalTransfer(transfer);
        return s3Record(transfer,transfer.recordedLocator().orElseThrow(),ResultTransfer.VerificationProof.TRUSTED_WORKER_MULTIPART,now);
    }
    /** 후보의 Multipart 증거만 구성하며 복구 자격과 채택 판단은 기존 후보 서비스가 검사한다. */
    public static RenderOutput verifiedCandidateMultipartS3(ResultTransfer transfer, Instant now) {
        MultipartEvidence.requireVerifiedCandidateTransfer(transfer);
        return s3Record(transfer, transfer.recordedLocator().orElseThrow(), ResultTransfer.VerificationProof.TRUSTED_WORKER_MULTIPART, now);
    }
    private static RenderOutput s3Record(ResultTransfer transfer,ResultLocator locator,ResultTransfer.VerificationProof proof,Instant now){
        RenderOutput output = new RenderOutput(transfer.getTaskId(), transfer.getAttemptId(), null,
                transfer.getFileFormat(), transfer.getExpectedSize(), now);
        output.storageBackend = ResultStorageBackend.S3;
        output.storageBucket = locator.bucket(); output.storageObjectKey = locator.objectKey();
        output.storageVersionId = locator.versionId(); output.resultTransferId = transfer.getId();
        output.sha256 = transfer.getWorkerWholeSha256(); output.verificationProof = proof;
        output.storageChecksumType = transfer.getStorageChecksumType(); output.storageChecksumValue = transfer.getStorageChecksumValue();
        return output;
    }

    public ResultLocator locator() {
        return storageBackend == ResultStorageBackend.DISK ? ResultLocator.disk(storagePath)
                : ResultLocator.s3(storageBucket, storageObjectKey, storageVersionId);
    }

    /** DB 식별자/시각을 제외한 동일 S3 결과 근거만 비교한다. */
    public boolean sameS3Identity(RenderOutput expected) {
        return storageBackend == ResultStorageBackend.S3 && expected.storageBackend == ResultStorageBackend.S3
                && Objects.equals(taskId, expected.taskId) && Objects.equals(attemptId, expected.attemptId)
                && locator().equals(expected.locator()) && Objects.equals(resultTransferId, expected.resultTransferId)
                && Objects.equals(sha256, expected.sha256) && fileFormat.equals(expected.fileFormat) && fileSize == expected.fileSize
                && verificationProof == expected.verificationProof && Objects.equals(storageChecksumType, expected.storageChecksumType)
                && Objects.equals(storageChecksumValue, expected.storageChecksumValue);
    }

}
