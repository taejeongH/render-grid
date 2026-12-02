package io.rendergrid.server.domain.output.entity;

import io.rendergrid.server.domain.output.model.ResultLocator;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 비활성 전송 기반이다. 이력 저장은 S3 검증이나 Task 완료를 실행하지 않는다. */
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "result_transfer")
public class ResultTransfer {
    public enum Purpose { NORMAL, CANDIDATE }
    public enum UploadMode { PUT, MULTIPART }
    public enum State { ISSUED, VERIFIED, HELD }
    // 마지막 값은 Output의 whole SHA 신뢰 출처다. transfer 자체의 저장소 검증 proof로 기록하지 않는다.
    public enum VerificationProof { STORAGE_CHECKSUM, AUTHORIZED_SINGLE_PUT, TRUSTED_WORKER_MULTIPART }
    public enum MultipartOperation { CREATING, READY, COMPLETING, COMPLETED, ABORTING, ABORTED }

    @Id
    private UUID id;
    @Version
    @Column(name = "row_version", nullable = false)
    private Long rowVersion;
    @Column(name = "task_id", nullable = false)
    private long taskId;
    @Column(name = "attempt_id", nullable = false)
    private long attemptId;
    @Column(name = "execution_round", nullable = false)
    private int executionRound;
    @Column(name = "input_fingerprint", nullable = false, length = 64)
    private String inputFingerprint;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Purpose purpose;
    @Column(nullable = false)
    private String bucket;
    @Column(name = "object_key", nullable = false)
    private String objectKey;
    @Column(name = "expected_size", nullable = false)
    private long expectedSize;
    @Column(name = "file_format", nullable = false)
    private String fileFormat;
    @Column(name = "worker_whole_sha256", nullable = false, length = 64)
    private String workerWholeSha256;
    @Enumerated(EnumType.STRING)
    @Column(name = "upload_mode", nullable = false)
    private UploadMode uploadMode = UploadMode.PUT;
    @Column(name = "storage_target_fingerprint", length = 64)
    private String storageTargetFingerprint;
    @Column(name = "upload_authorized_until")
    private Instant uploadAuthorizedUntil;
    @Column(name = "multipart_upload_id")
    private String multipartUploadId;
    @Column(name="multipart_plan",columnDefinition="TEXT")
    private String multipartPlan;
    @Enumerated(EnumType.STRING) @Column(name="multipart_operation")
    private MultipartOperation multipartOperation;
    @Column(name="multipart_completion_manifest",columnDefinition="TEXT")
    private String multipartCompletionManifest;
    @Column(name="multipart_receipt",columnDefinition="TEXT")
    private String multipartReceipt;
    @Column(name = "version_id")
    private String versionId;
    @Column(name = "storage_checksum_algorithm")
    private String storageChecksumAlgorithm;
    @Column(name = "storage_checksum_type")
    private String storageChecksumType;
    @Column(name = "storage_checksum_value")
    private String storageChecksumValue;
    @Enumerated(EnumType.STRING)
    @Column(name = "verification_proof")
    private VerificationProof verificationProof;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private State state;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public ResultTransfer(UUID id, long taskId, long attemptId, int executionRound,
                          String inputFingerprint, Purpose purpose, String bucket, String objectKey,
                          long expectedSize, String fileFormat, String workerWholeSha256, Instant now) {
        if (id == null || taskId <= 0 || attemptId <= 0 || executionRound <= 0 || expectedSize <= 0
                || purpose == null || now == null)
            throw new IllegalArgumentException("전송 소유권과 크기 및 생성 시각이 필요합니다.");
        requireSha(inputFingerprint); requireSha(workerWholeSha256);
        requireText(bucket); requireText(objectKey);
        if (!"PNG".equals(fileFormat) && !"EXR".equals(fileFormat))
            throw new IllegalArgumentException("지원하는 결과 형식이 필요합니다.");
        this.id = id; this.taskId = taskId; this.attemptId = attemptId; this.executionRound = executionRound;
        this.inputFingerprint = inputFingerprint; this.purpose = purpose; this.bucket = bucket;
        this.objectKey = objectKey; this.expectedSize = expectedSize; this.fileFormat = fileFormat;
        this.workerWholeSha256 = workerWholeSha256;
        this.state = State.ISSUED; this.createdAt = now; this.updatedAt = now;
    }

    public void bindMultipartUpload(String uploadId, Instant now) {
        requireIssued(); requireText(uploadId); Objects.requireNonNull(now, "갱신 시각이 필요합니다.");
        if (multipartUploadId != null && !multipartUploadId.equals(uploadId))
            throw new IllegalStateException("기존 Multipart 식별자를 바꿀 수 없습니다.");
        multipartUploadId = uploadId; uploadMode = UploadMode.MULTIPART; updatedAt = now;
    }

    /** 저장소 호출 전에 진행권을 영속 예약한다. 같은 계획의 재요청도 새 Create를 허용하지 않는다. */
    public void reserveMultipart(String plan,String target,Instant expiresAt,Instant now) {
        requireIssued();requireText(plan);requireSha(target);
        if(multipartPlan!=null || multipartUploadId!=null || hasPutAuthorization()
                || expiresAt==null || !expiresAt.isAfter(now))throw new IllegalStateException("새 Multipart 계획만 예약할 수 있습니다.");
        uploadMode=UploadMode.MULTIPART;multipartPlan=plan;storageTargetFingerprint=target;
        uploadAuthorizedUntil=expiresAt;multipartOperation=MultipartOperation.CREATING;updatedAt=now;
    }
    public void multipartCreated(String uploadId,Instant now) {
        requireMultipart(MultipartOperation.CREATING);bindMultipartUpload(uploadId,now);multipartOperation=MultipartOperation.READY;
    }
    public void authorizeMultipartUntil(Instant expiresAt,Instant now) {
        requireMultipart(MultipartOperation.READY);
        if(expiresAt==null || !expiresAt.isAfter(now))throw new IllegalArgumentException("파트 URL 만료 시각이 유효하지 않습니다.");
        if(expiresAt.isAfter(uploadAuthorizedUntil)){uploadAuthorizedUntil=expiresAt;updatedAt=now;}
    }
    public void reserveMultipartOperation(MultipartOperation next,String manifest,Instant now) {
        requireMultipart(MultipartOperation.READY);
        if(next!=MultipartOperation.COMPLETING && next!=MultipartOperation.ABORTING)throw new IllegalArgumentException("서버 완료 또는 중단만 예약할 수 있습니다.");
        if(next==MultipartOperation.COMPLETING)requireText(manifest);
        multipartOperation=next;multipartCompletionManifest=manifest;updatedAt=now;
    }
    public void completeMultipartEvidence(String version,String composite,String receipt,Instant now) {
        requireMultipart(MultipartOperation.COMPLETING);requireText(receipt);
        recordVerification(version,"SHA256","COMPOSITE",composite,now);
        if(state==State.VERIFIED)multipartOperation=MultipartOperation.COMPLETED;
        multipartReceipt=receipt;
    }
    public void abortMultipartEvidence(String receipt,Instant now) {
        requireMultipart(MultipartOperation.ABORTING);requireText(receipt);
        multipartReceipt=receipt;multipartOperation=MultipartOperation.ABORTED;hold(now);
    }
    /** 불명확 결과는 근거만 남기고 권한을 재발급하지 않는다. */
    public void holdMultipart(String receipt,Instant now) {
        if(multipartPlan==null)throw new IllegalStateException("Multipart 계획이 없습니다.");
        if(receipt!=null)multipartReceipt=receipt;
        hold(now);
    }
    private void requireMultipart(MultipartOperation expected) {
        requireIssued();
        if(uploadMode!=UploadMode.MULTIPART || multipartPlan==null || multipartOperation!=expected)
            throw new IllegalStateException("Multipart 진행 상태가 요청과 다릅니다.");
    }

    public void recordPutAuthorization(String targetFingerprint, Instant expiresAt, Instant now) {
        requireIssued(); requireSha(targetFingerprint);
        if (uploadMode != UploadMode.PUT || expiresAt == null || now == null || !expiresAt.isAfter(now))
            throw new IllegalArgumentException("단일 PUT 허가에는 유효한 만료 시각이 필요합니다.");
        if (storageTargetFingerprint != null && !storageTargetFingerprint.equals(targetFingerprint))
            throw new IllegalStateException("기존 저장소 대상을 바꿀 수 없습니다.");
        storageTargetFingerprint = targetFingerprint;
        // 짧은 재발급으로 기존 URL의 더 긴 권한 수명을 잊지 않는다.
        if (uploadAuthorizedUntil == null || expiresAt.isAfter(uploadAuthorizedUntil)) uploadAuthorizedUntil = expiresAt;
        updatedAt = now;
    }

    /**
     * 외부 검증 근거만 기록한다. VERIFIED 재요청은 완전히 동일한 근거만 멱등 허용한다.
     * ISSUED의 버전 불명은 보존하지만 이미 기록된 근거를 재요청으로 HELD로 바꾸지는 않는다.
     * 실제 HEAD와 권한 검사는 서비스가 담당하며 의도적인 보류는 hold를 별도로 호출한다.
     */
    public void recordVerification(String exactVersionId, String algorithm, String type, String value, Instant now) {
        recordVerification(exactVersionId, algorithm, type, value, VerificationProof.STORAGE_CHECKSUM, now);
    }

    /** 서버 단일 PUT 허가와 일치하는 HEAD SHA를 기록한다. 누락된 Storage type은 null 그대로 보존한다. */
    public void recordAuthorizedPutVerification(String exactVersionId, String value, Instant now) {
        if (!hasPutAuthorization()) throw new IllegalStateException("서버의 단일 PUT 허가 근거가 필요합니다.");
        recordVerification(exactVersionId, "SHA256", null, value, VerificationProof.AUTHORIZED_SINGLE_PUT, now);
    }

    public boolean hasPutAuthorization() {
        return uploadMode == UploadMode.PUT && multipartUploadId == null
                && storageTargetFingerprint != null && uploadAuthorizedUntil != null;
    }

    private void recordVerification(String exactVersionId, String algorithm, String type, String value,
                                   VerificationProof proof, Instant now) {
        Objects.requireNonNull(now, "갱신 시각이 필요합니다.");
        if (state == State.VERIFIED) {
            if (Objects.equals(exactVersionId, versionId) && Objects.equals(algorithm, storageChecksumAlgorithm)
                    && Objects.equals(type, storageChecksumType) && Objects.equals(value, storageChecksumValue)
                    && proof == verificationProof) return;
            throw new IllegalStateException("기록한 객체 버전과 검증 근거를 바꿀 수 없습니다.");
        }
        requireIssued();
        if (exactVersionId == null || exactVersionId.isBlank() || "null".equals(exactVersionId)) {
            hold(now);
            return;
        }
        ResultLocator.s3(bucket, objectKey, exactVersionId);
        if (!"SHA256".equals(algorithm) || (proof == VerificationProof.STORAGE_CHECKSUM
                ? (!"FULL_OBJECT".equals(type) && !"COMPOSITE".equals(type)) : type != null || !hasPutAuthorization()))
            throw new IllegalArgumentException("지원하는 저장소 체크섬 종류가 필요합니다.");
        requireText(value);
        versionId = exactVersionId; storageChecksumAlgorithm = algorithm;
        storageChecksumType = type; storageChecksumValue = value; verificationProof = proof;
        state = State.VERIFIED; updatedAt = now;
    }

    /** 명시적인 보류 요청은 VERIFIED도 HELD로 바꾸되 근거를 보존한다. 재검증·확정·삭제 권한은 없다. */
    public void hold(Instant now) {
        Objects.requireNonNull(now, "갱신 시각이 필요합니다.");
        state = State.HELD; updatedAt = now;
    }

    public Optional<ResultLocator> recordedLocator() {
        return versionId == null ? Optional.empty() : Optional.of(ResultLocator.s3(bucket, objectKey, versionId));
    }

    private void requireIssued() {
        if (state != State.ISSUED) throw new IllegalStateException("허가 상태의 전송만 변경할 수 있습니다.");
    }
    private static void requireText(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("전송 식별자와 검증 값이 필요합니다.");
    }
    private static void requireSha(String value) {
        if (value == null || !value.matches("[0-9a-fA-F]{64}"))
            throw new IllegalArgumentException("64자리 SHA-256 값이 필요합니다.");
    }
}
