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
            throw new IllegalArgumentException("SERVER_URL must be an HTTP(S) origin without credentials");
        }
        String blender = env.getOrDefault("BLENDER_EXECUTABLE", "blender");
        if (blender.isBlank()) {
            throw new IllegalArgumentException("BLENDER_EXECUTABLE must not be blank");
        }
        return new WorkerConfiguration(name, server, directory, blender);
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(key + " must be configured");
        }
        return value;
    }
}
