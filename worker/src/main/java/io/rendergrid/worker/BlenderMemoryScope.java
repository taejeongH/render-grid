package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Attempt별 새 cgroup을 사용해 다른 실행의 OOM 카운터가 섞이지 않도록 한다. */
final class BlenderMemoryScope implements AutoCloseable {
    private final Path directory;
    private final long limitBytes;

    private BlenderMemoryScope(Path directory, long limitBytes) {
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

    /** 실행이 끝난 뒤 그룹이 비었는지 검사해 자식 프로세스를 놓친 채 슬롯을 반환하지 않는다. */
    MemoryUsage finish() throws IOException {
        if (!Files.readString(directory.resolve("cgroup.procs")).isBlank()) {
            Files.writeString(directory.resolve("cgroup.kill"), "1");
            boolean interrupted = false;
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!Files.readString(directory.resolve("cgroup.procs")).isBlank()) {
                if (System.nanoTime() >= deadline) throw new IOException("Blender cgroup 종료를 확인하지 못했습니다. 슬롯을 반환하지 않습니다.");
                try { Thread.sleep(10); }
                catch (InterruptedException failure) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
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
