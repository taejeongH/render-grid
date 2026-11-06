package io.rendergrid.worker;

public record AssignedTask(long taskId, long attemptId, long projectId, String blendFile,
                           String sceneName, int frameNumber, String renderEngine, String device,
                           String recoverySecret, String inputFingerprint, int executionRound) {
    public AssignedTask(long taskId, long attemptId, long projectId, String blendFile,
                        String sceneName, int frameNumber, String renderEngine, String device) {
        this(taskId, attemptId, projectId, blendFile, sceneName, frameNumber, renderEngine, device, null, null, 1);
    }
    @Override public String toString() { return "AssignedTask[attemptId=" + attemptId + ", 인증 정보 보호됨]"; }
    public AssignedTask {
        if (executionRound < 1 || (recoverySecret != null || inputFingerprint != null)
                && (recoverySecret == null || !recoverySecret.matches("[A-Za-z0-9_-]{43}")
                    || inputFingerprint == null || !inputFingerprint.matches("[a-f0-9]{64}"))) {
            throw new IllegalArgumentException("할당된 작업의 복구 자격 또는 입력 식별값이 유효하지 않습니다.");
        }
        if (taskId < 1 || attemptId < 1 || projectId < 1 || blendFile == null || blendFile.isBlank()
                || sceneName == null || sceneName.isBlank() || !"CYCLES".equals(renderEngine) || !"CPU".equals(device)) {
            throw new IllegalArgumentException("할당된 렌더링 작업 정보가 유효하지 않습니다.");
        }
    }
}
