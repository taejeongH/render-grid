package io.rendergrid.worker;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.time.Duration;

public record WorkerConfiguration(String name, URI serverUrl, Path workDirectory,
                                  String blenderExecutable, String apiToken, Duration heartbeatInterval, Duration claimInterval,
                                  WorkerMemoryConfiguration memoryConfiguration) {
    private static final long DEFAULT_CLAIM_INTERVAL_MILLIS = 2_000;

    public WorkerConfiguration(String name, URI serverUrl, Path workDirectory, String blenderExecutable,
                               String apiToken, Duration heartbeatInterval, Duration claimInterval) {
        this(name, serverUrl, workDirectory, blenderExecutable, apiToken, heartbeatInterval, claimInterval, null);
    }

    public WorkerConfiguration(String name, URI serverUrl, Path workDirectory, String blenderExecutable,
                               String apiToken, Duration heartbeatInterval) {
        this(name, serverUrl, workDirectory, blenderExecutable, apiToken, heartbeatInterval,
                Duration.ofMillis(DEFAULT_CLAIM_INTERVAL_MILLIS));
    }
    public WorkerConfiguration {
        if (claimInterval == null || claimInterval.compareTo(Duration.ofMillis(1)) < 0
                || claimInterval.compareTo(Duration.ofDays(365)) > 0) {
            throw new IllegalArgumentException("claim 주기는 1밀리초 이상 365일 이하여야 합니다.");
        }
        if (apiToken == null || apiToken.isBlank() || apiToken.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("INTERNAL_API_TOKEN은 공백 없이 설정해야 합니다.");
        }
        if (heartbeatInterval == null || heartbeatInterval.toMillis() < 1 || heartbeatInterval.compareTo(Duration.ofDays(365)) > 0) {
            throw new IllegalArgumentException("Heartbeat 주기는 1밀리초 이상 365일 이하여야 합니다.");
        }
    }

    private static Duration claimInterval(Map<String, String> env) {
        try {
            String value = env.getOrDefault("WORKER_CLAIM_INTERVAL_MILLIS", Long.toString(DEFAULT_CLAIM_INTERVAL_MILLIS));
            return Duration.ofMillis(Long.parseLong(value));
        }
        catch (NumberFormatException failure) {
            throw new IllegalArgumentException("WORKER_CLAIM_INTERVAL_MILLIS는 정수여야 합니다.", failure);
        }
    }

    @Override public String toString() { return "WorkerConfiguration[name=" + name + ", 인증 정보 보호됨]"; }
    /**
     * 독립 Worker의 필수 이름·작업 공간·인증과 서버 주소·실행 파일·주기를 환경에서 읽고 검증한다.
     */
    public static WorkerConfiguration fromEnvironment(Map<String, String> env) {
        String name = required(env, "WORKER_NAME");
        Path directory = Path.of(required(env, "WORKER_WORK_DIRECTORY")).toAbsolutePath().normalize();
        URI server = URI.create(env.getOrDefault("SERVER_URL", "http://localhost:8080"));
        if (!("http".equals(server.getScheme()) || "https".equals(server.getScheme()))
                || server.getHost() == null || server.getUserInfo() != null
                || server.getQuery() != null || server.getFragment() != null
                || !(server.getPath().isEmpty() || server.getPath().equals("/"))) {
            throw new IllegalArgumentException("SERVER_URL은 인증 정보, 경로, 쿼리 및 프래그먼트가 없는 HTTP(S) 서버 주소여야 합니다.");
        }
        String blender = env.getOrDefault("BLENDER_EXECUTABLE", "blender");
        if (blender.isBlank()) {
            throw new IllegalArgumentException("BLENDER_EXECUTABLE은 비어 있을 수 없습니다.");
        }
        long seconds;
        try {
            seconds = Long.parseLong(env.getOrDefault("WORKER_HEARTBEAT_INTERVAL_SECONDS", "10"));
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("WORKER_HEARTBEAT_INTERVAL_SECONDS는 정수여야 합니다.", failure);
        }
        if (seconds < 1 || seconds > 31536000) {
            throw new IllegalArgumentException("WORKER_HEARTBEAT_INTERVAL_SECONDS는 1 이상 31536000 이하여야 합니다.");
        }
        return new WorkerConfiguration(name, server, directory, blender, required(env, "INTERNAL_API_TOKEN"), Duration.ofSeconds(seconds), claimInterval(env), WorkerMemoryConfiguration.fromEnvironment(env));
    }

    /**
     * 필수 환경 변수의 누락과 공백 값을 기동 시점에 거부한다.
     */
    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(key + " 환경 변수를 설정해야 합니다.");
        }
        return value;
    }
}
