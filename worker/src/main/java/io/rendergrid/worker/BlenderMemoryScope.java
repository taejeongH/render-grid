package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Attempt별 새 cgroup을 사용해 다른 실행의 OOM 카운터가 섞이지 않도록 한다. */
class BlenderMemoryScope implements AutoCloseable {
    private final Path directory;
    private final long limitBytes;

    BlenderMemoryScope(Path directory, long limitBytes) {
        this.directory = directory;
        this.limitBytes = limitBytes;
    }

    static BlenderMemoryScope create(WorkerMemoryConfiguration configuration, String name) throws IOException {
        Path directory = Files.createDirectory(configuration.cgroupRoot().resolve(name));
        BlenderMemoryScope scope = new BlenderMemoryScope(directory, configuration.renderLimitBytes());
        try {
            Files.writeString(directory.resolve("memory.max"), Long.toString(configuration.renderLimitBytes()));
            Files.writeString(directory.resolve("memory.swap.max"), "0");
            Files.writeString(directory.resolve("memory.oom.group"), "1");
            return scope;
        } catch (IOException | RuntimeException failure) {
            try { scope.close(); } catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }

    /** exec 이전에 자기 PID를 이동한다. 프로세스 생성 후 이동하면 초기 할당 메모리가 부모에 남을 수 있다. */
    List<String> command(List<String> blenderCommand, Path workspace) throws IOException {
        Path launcher = workspace.resolve("memory-launch.sh");
        Files.writeString(launcher, "#!/bin/sh\nset -eu\nprintf '%s\\n' \"$$\" > \"$1/cgroup.procs\"\nshift\nexec \"$@\"\n");
        var command = new ArrayList<>(List.of("/bin/sh", launcher.toString(), directory.toString()));
        command.addAll(blenderCommand);
        return command;
    }

    /** 그룹 전체의 종료를 확인한다. 관측 정보 조회나 빈 디렉터리 정리의 성공 여부와 구분한다. */
    void stopAndAwait() throws IOException {
        if (!isPopulated()) return;
        Files.writeString(directory.resolve("cgroup.kill"), "1");
        boolean interrupted = false;
        long deadline = System.nanoTime() + 5_000_000_000L;
        try {
            while (isPopulated()) {
                if (System.nanoTime() >= deadline) throw new IOException("Blender cgroup 종료를 확인하지 못했습니다. 슬롯을 반환하지 않습니다.");
                try { Thread.sleep(10); }
                catch (InterruptedException failure) { interrupted = true; }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** 직접 PID 목록만 확인하면 하위 그룹의 프로세스를 놓칠 수 있으므로 재귀적인 커널 상태를 사용한다. */
    private boolean isPopulated() throws IOException {
        for (String line : Files.readAllLines(directory.resolve("cgroup.events"))) {
            String[] entry = line.split("\\s+");
            if (entry.length == 2 && "populated".equals(entry[0])) {
                if ("0".equals(entry[1])) return false;
                if ("1".equals(entry[1])) return true;
            }
        }
        throw new IOException("Blender cgroup의 프로세스 종료 상태를 확인할 수 없습니다.");
    }

    /** 종료가 확인된 이후 커널 관측값을 읽는다. 읽기 실패를 프로세스 생존으로 해석하지 않는다. */
    MemoryUsage readMemoryUsage() throws IOException {
        long oom = 0;
        long killed = 0;
        for (String line : Files.readAllLines(directory.resolve("memory.events.local"))) {
            String[] entry = line.split("\\s+");
            if ("oom".equals(entry[0])) oom = Long.parseLong(entry[1]);
            if ("oom_kill".equals(entry[0])) killed = Long.parseLong(entry[1]);
        }
        return new MemoryUsage(limitBytes, Long.parseLong(Files.readString(directory.resolve("memory.peak")).trim()), oom, killed);
    }

    @Override public void close() throws IOException { Files.delete(directory); }
}
