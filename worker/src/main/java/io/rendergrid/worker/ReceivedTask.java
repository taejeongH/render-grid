package io.rendergrid.worker;

import java.time.Instant;

/** 비밀값이 없는 TEST 수신 입력이다. 로컬 자격 저장과 서버 수신 확인을 모두 마치기 전에는 실행하지 않는다. */
public record ReceivedTask(long taskId, long attemptId, Instant leaseExpiresAt, long projectId, String blendFile,
                           String sceneName, int frameNumber, String renderEngine, String device,
                           String inputFingerprint, int executionRound) {}
