package io.rendergrid.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class BlenderMemoryScopeTest {
    @TempDir Path directory;

    @Test void nestedGroupPopulationIsKilledEvenWhenDirectPidListIsEmpty() throws Exception {
        Files.writeString(directory.resolve("cgroup.procs"), "");
        Files.writeString(directory.resolve("cgroup.events"), "populated 1\nfrozen 0\n");
        Files.writeString(directory.resolve("cgroup.kill"), "0");
        var scope = new BlenderMemoryScope(directory, 1024);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cleared = executor.submit(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!Files.readString(directory.resolve("cgroup.kill")).equals("1")) {
                    if (System.nanoTime() > deadline) throw new IOException("그룹 종료 요청이 도착하지 않았습니다.");
                    Thread.sleep(5);
                }
                Path stopped = directory.resolve("stopped-events");
                Files.writeString(stopped, "populated 0\nfrozen 0\n");
                Files.move(stopped, directory.resolve("cgroup.events"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return true;
            });
            scope.stopAndAwait();
            assertTrue(cleared.get(3, TimeUnit.SECONDS));
            assertEquals("1", Files.readString(directory.resolve("cgroup.kill")));
        }
    }

    @Test void missingPopulationValueIsNotTreatedAsAnEmptyGroup() throws Exception {
        Files.writeString(directory.resolve("cgroup.procs"), "");
        Files.writeString(directory.resolve("cgroup.events"), "frozen 0\n");
        assertThrows(IOException.class, () -> new BlenderMemoryScope(directory, 1024).stopAndAwait());
    }

    /** private cgroup TEST 컨테이너에서만 호출한다. 운영 정리 정책으로 사용하지 않는다. */
    public static class LinuxChildProbe {
        public static void main(String[] args) throws Exception {
            Path group = Path.of(args[0]);
            if (!Files.readString(group.resolve("cgroup.procs")).isBlank()
                    || !Files.readString(group.resolve("cgroup.events")).contains("populated 1")) {
                throw new IllegalStateException("직접 PID 없이 하위 그룹만 실행 중인 검증 조건이 필요합니다.");
            }
            var scope = new BlenderMemoryScope(group, 10485760);
            scope.stopAndAwait();
            if (!Files.readString(group.resolve("cgroup.events")).contains("populated 0")) {
                throw new IllegalStateException("하위 프로세스 종료를 확인하지 못했습니다.");
            }
            MemoryUsage usage = scope.readMemoryUsage();
            boolean deleteFailed = false;
            try { scope.close(); }
            catch (IOException expected) { deleteFailed = true; }
            if (!deleteFailed) throw new IllegalStateException("빈 하위 디렉터리로 인한 삭제 실패가 재현되지 않았습니다.");
            // 이 검증에서 만든 빈 그룹만 제거한다. 실행 중인 그룹이나 다른 Worker는 건드리지 않는다.
            Files.delete(group.resolve("nested"));
            scope.close();
            System.out.println("nestedStopped=true deleteFailureObserved=true oom=" + usage.oomCount());
        }
    }
}
