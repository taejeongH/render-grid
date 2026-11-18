package io.rendergrid.worker;

import java.time.Instant;

/** TEST 수신 데이터다. 수신 확인과 자격 바인딩 전에는 실행 가능한 AssignedTask로 변환하지 않는다. */
public record ReceivedTask(long taskId, long attemptId, Instant leaseExpiresAt, long projectId, String blendFile,
                           String sceneName, int frameNumber, String renderEngine, String device,
                           String inputFingerprint, int executionRound) {}
