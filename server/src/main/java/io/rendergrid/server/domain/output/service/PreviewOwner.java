package io.rendergrid.server.domain.output.service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;

/** 재시작 뒤에는 기록된 PID에 신호를 보내지 않는다. 종료가 입증되지 않은 작업은 원위치에 보존한다. */
final class PreviewOwner {
    enum State { NONE, LIVE, UNKNOWN }

    private PreviewOwner() {}

    static void write(Path directory, Set<ProcessHandle> handles) throws IOException {
        StringBuilder text = new StringBuilder("v2\n");
        for (var handle : handles) {
            text.append(handle.pid()).append(' ')
                    .append(handle.info().startInstant().map(Instant::toString).orElse("unknown")).append('\n');
        }
        if (handles.isEmpty()) text.append("starting\n");
        Path temporary = directory.resolve("blender.pids.tmp");
        try (var channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = StandardCharsets.UTF_8.encode(text.toString());
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        Files.move(temporary, directory.resolve("blender.pids"), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING);
    }

    static State inspect(Path work) throws IOException {
        if (Files.notExists(work)) return State.NONE;
        State state = State.NONE;
        try (var paths = Files.walk(work, 2)) {
            for (Path marker : paths.filter(p -> p.endsWith("blender.pids") || p.endsWith("blender.pids.tmp")).toList()) {
                state = State.UNKNOWN;
                if (Files.isSymbolicLink(marker) || Files.size(marker) > 65536 || marker.endsWith("blender.pids.tmp")) continue;
                var lines = new String(Files.readAllBytes(marker), StandardCharsets.UTF_8).lines().toList();
                if (lines.isEmpty() || !"v2".equals(lines.getFirst())) continue;
                for (String line : lines.subList(1, lines.size())) {
                    String[] fields = line.split(" ");
                    if (fields.length != 2) continue;
                    try {
                        var process = ProcessHandle.of(Long.parseLong(fields[0]));
                        Instant start = Instant.parse(fields[1]);
                        if (process.filter(ProcessHandle::isAlive).flatMap(h -> h.info().startInstant())
                                .filter(start::equals).isPresent()) return State.LIVE;
                    } catch (IllegalArgumentException | DateTimeParseException malformed) {
                        // 손상된 행 뒤에 시작 시각이 일치하는 살아 있는 자식이 있을 수 있다.
                        continue;
                    }
                }
            }
        }
        return state;
    }
}
