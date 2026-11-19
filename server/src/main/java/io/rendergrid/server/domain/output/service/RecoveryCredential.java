package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.task.entity.Task;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/** Pull은 최초 할당에서 비밀값을 발급하고 중앙 배정은 Worker 발급 값을 바인딩한다. 서버에는 해시만 보관한다. */
public final class RecoveryCredential {
    private RecoveryCredential() {}

    public static String issue() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", failure);
        }
    }

    public static boolean matches(String secret, String expectedHash) {
        return secret != null && secret.length() == 43 && expectedHash != null
                && MessageDigest.isEqual(hash(secret).getBytes(StandardCharsets.US_ASCII),
                    expectedHash.getBytes(StandardCharsets.US_ASCII));
    }

    /** 불변 프로젝트와 Job 입력을 실행 회차 및 렌더 계약 버전과 함께 식별한다. */
    public static String fingerprint(Job job, Task task) {
        return hash(JsonMapper.builder().build().writeValueAsString(List.of("cycles-cpu-v1",
                job.getProjectId(), job.getBlendFilePath(), job.getSceneName(), task.getId(),
                task.getFrameNumber(), task.getExecutionRound())));
    }
}
