package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Blender만 제한할 수 있도록 미리 위임된 cgroup과 명시적 메모리 예산을 사용한다. */
public record WorkerMemoryConfiguration(Path cgroupRoot, long renderLimitBytes, long reserveBytes) {
    public WorkerMemoryConfiguration {
        if (cgroupRoot == null || !cgroupRoot.isAbsolute() || renderLimitBytes < 1 || renderLimitBytes == Long.MAX_VALUE
                || reserveBytes < 1 || renderLimitBytes > Long.MAX_VALUE - reserveBytes) {
            throw new IllegalArgumentException("cgroup 절대 경로와 양수인 Blender 상한 및 Worker 여유 메모리를 설정해야 합니다.");
        }
        cgroupRoot = cgroupRoot.normalize();
    }

    /** 비활성화가 기본이다. 일부 설정만으로 무제한 실행에 조용히 돌아가지 않는다. */
    public static WorkerMemoryConfiguration fromEnvironment(Map<String, String> env) {
        String mode = env.getOrDefault("WORKER_MEMORY_ISOLATION", "NONE");
        if ("NONE".equals(mode)) return null;
        if (!"CGROUP_V2".equals(mode)) throw new IllegalArgumentException("WORKER_MEMORY_ISOLATION은 NONE 또는 CGROUP_V2여야 합니다.");
        try {
            return new WorkerMemoryConfiguration(Path.of(env.getOrDefault("WORKER_CGROUP_ROOT", "")),
                    Long.parseLong(env.getOrDefault("BLENDER_MEMORY_LIMIT_BYTES", "")),
                    Long.parseLong(env.getOrDefault("WORKER_MEMORY_RESERVE_BYTES", "")));
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Blender 상한과 Worker 여유 메모리를 바이트 단위 정수로 설정해야 합니다.", failure);
        }
    }

    /** Worker가 등록되기 전에 격리 권한과 상위 한도를 확인한다. 호스트의 cgroup 구성은 변경하지 않는다. */
    public void validate() throws IOException {
        if (!System.getProperty("os.name").toLowerCase().contains("linux")
                || !"cgroup2".equals(Files.getFileStore(cgroupRoot).type())) {
            throw new IOException("Blender 메모리 격리는 Linux cgroup v2에서만 지원합니다.");
        }
        if (!Files.readString(cgroupRoot.resolve("cgroup.subtree_control")).trim().contains("memory")
                || !Files.readString(cgroupRoot.resolve("cgroup.procs")).isBlank()) {
            throw new IOException("memory 컨트롤러가 활성화되고 직접 프로세스가 없는 cgroup을 위임해야 합니다.");
        }
        Path ancestor = cgroupRoot;
        boolean finiteLimit = false;
        while (ancestor != null && Files.exists(ancestor.resolve("memory.max"))) {
            String value = Files.readString(ancestor.resolve("memory.max")).trim();
            if (!"max".equals(value)) {
                finiteLimit = true;
                if (Long.parseLong(value) < renderLimitBytes + reserveBytes) {
                    throw new IOException("Blender 상한과 Worker 여유 메모리의 합이 상위 cgroup 한도를 초과합니다.");
                }
            }
            ancestor = ancestor.getParent();
        }
        if (!finiteLimit) throw new IOException("전체 메모리 한도가 설정된 cgroup이 필요합니다.");
        Path control = cgroupRoot.resolve("worker-control");
        if (!Files.readAllLines(control.resolve("cgroup.procs")).contains(Long.toString(ProcessHandle.current().pid()))
                || !Files.readString(control.resolve("memory.max")).trim().equals(Long.toString(reserveBytes))) {
            throw new IOException("Worker는 설정한 여유 메모리 한도의 worker-control 그룹에서 실행해야 합니다.");
        }
        // 실제 생성과 제어 파일 쓰기까지 확인한다. 권한이 부족하면 첫 배정 전에 기동을 중단한다.
        try (BlenderMemoryScope ignored = BlenderMemoryScope.create(this, "startup-" + ProcessHandle.current().pid())) { }
    }
}
