package io.rendergrid.worker;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

public record WorkerConfiguration(String name, URI serverUrl, Path workDirectory,
                                  String blenderExecutable) {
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
        return new WorkerConfiguration(name, server, directory, blender);
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(key + " 환경 변수를 설정해야 합니다.");
        }
        return value;
    }
}
