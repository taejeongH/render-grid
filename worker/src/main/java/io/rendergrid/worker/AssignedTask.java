package io.rendergrid.worker;

public record AssignedTask(long taskId, long attemptId, long projectId, String blendFile,
                           String sceneName, int frameNumber, String renderEngine, String device) {
    public AssignedTask {
        if (taskId < 1 || attemptId < 1 || projectId < 1 || blendFile == null || blendFile.isBlank()
                || sceneName == null || sceneName.isBlank() || !"CYCLES".equals(renderEngine) || !"CPU".equals(device)) {
            throw new IllegalArgumentException("할당된 렌더링 작업 정보가 유효하지 않습니다.");
        }
    }
}
