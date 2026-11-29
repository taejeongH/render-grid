package io.rendergrid.worker;

import java.util.UUID;

/** URL과 자격 및 추정한 서버 proof를 저장하지 않는 전송 관측 기록이다. */
record S3TransferReceipt(UUID transferId, Purpose purpose, UploadMode uploadMode, long taskId, long attemptId, long workerId,
        int executionRound, String inputFingerprint, String fileFormat, long fileSize, String wholeSha256,
        Stage stage, String exactVersionId, boolean held) {
    enum Purpose { NORMAL, CANDIDATE }
    enum UploadMode { PUT }
    enum Stage { AUTHORIZED, PUT_STARTED, UPLOADED, SERVER_VERIFIED, FINAL_ACKNOWLEDGED }
    S3TransferReceipt {
        if (transferId == null || purpose == null || uploadMode == null || taskId < 1 || attemptId < 1 || workerId < 1 || executionRound < 1
                || inputFingerprint == null || !inputFingerprint.matches("[0-9a-f]{64}")
                || !("PNG".equals(fileFormat) || "EXR".equals(fileFormat)) || fileSize < 1
                || wholeSha256 == null || !wholeSha256.matches("[0-9a-f]{64}") || stage == null)
            throw new IllegalArgumentException("전송 영수증의 입력 결합이 유효하지 않습니다.");
        if ((stage == Stage.AUTHORIZED || stage == Stage.PUT_STARTED) ? exactVersionId != null
                : exactVersionId == null || exactVersionId.isBlank() || "null".equals(exactVersionId))
            throw new IllegalArgumentException("전송 단계와 정확한 버전 기록이 일치하지 않습니다.");
    }
    boolean matches(ResultJournal.Entry entry) {
        return taskId == entry.task().taskId() && attemptId == entry.task().attemptId() && workerId == entry.workerId()
                && executionRound == entry.task().executionRound() && inputFingerprint.equals(entry.task().inputFingerprint())
                && fileFormat.equals(entry.fileFormat()) && fileSize == entry.fileSize() && wholeSha256.equals(entry.sha256());
    }
    boolean sameBinding(S3TransferReceipt other) {
        return transferId.equals(other.transferId) && purpose == other.purpose && uploadMode == other.uploadMode && taskId == other.taskId
                && attemptId == other.attemptId && workerId == other.workerId && executionRound == other.executionRound
                && inputFingerprint.equals(other.inputFingerprint) && fileFormat.equals(other.fileFormat)
                && fileSize == other.fileSize && wholeSha256.equals(other.wholeSha256);
    }
    @Override public String toString() { return "S3TransferReceipt[attemptId=" + attemptId + ", stage=" + stage + ", held=" + held + "]"; }
}
