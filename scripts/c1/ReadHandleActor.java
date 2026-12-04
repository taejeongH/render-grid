import com.sun.nio.file.ExtendedOpenOption;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** 자기 루트의 파일만 다루는 TEST actor다. Job 확인 전 permit이 없으면 파일 명령을 실행하지 않는다. */
public final class ReadHandleActor {
    private final Path root;
    private final String actor;
    private FileChannel channel;
    private MappedByteBuffer mapping;
    private boolean token;
    private long generation;

    private ReadHandleActor(Path root, String actor) { this.root = root; this.actor = actor; }
    private Path file(String name) throws IOException {
        if (!name.matches("[a-z0-9-]+\\.bin")) throw new IOException("소유 파일 이름이 유효하지 않습니다.");
        return root.resolve(name);
    }
    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private Map<String,Object> read(FileChannel source, int offset, int size) throws Exception {
        if (offset < 0 || size < 1 || size > 65536) throw new IOException("범위 상한을 넘었습니다.");
        ByteBuffer bytes = ByteBuffer.allocate(size);
        while (bytes.hasRemaining()) {
            int n = source.read(bytes, offset + bytes.position());
            if (n <= 0) throw new IOException("범위 바이트를 끝까지 읽지 못했습니다.");
        }
        return new LinkedHashMap<>(Map.of("status", "OK", "hex", HexFormat.of().formatHex(bytes.array()),
                "sha256", digest(bytes.array()), "readBytes", size, "tokenValid", token, "handleGeneration", generation));
    }
    private Map<String,Object> command(String[] args) throws Exception {
        switch (args[0]) {
            case "PROTECT":
                channel = FileChannel.open(file(args[1]), StandardOpenOption.READ,
                        ExtendedOpenOption.NOSHARE_WRITE, ExtendedOpenOption.NOSHARE_DELETE);
                token = true;
                generation++;
                return Map.of("status", "OK", "tokenValid", true, "handleGeneration", generation);
            case "OPEN_WRITE":
                channel = FileChannel.open(file(args[1]), StandardOpenOption.READ, StandardOpenOption.WRITE);
                return Map.of("status", "OK");
            case "MAP_KEEP", "MAP_CLOSE":
                channel = FileChannel.open(file(args[1]), StandardOpenOption.READ, StandardOpenOption.WRITE);
                mapping = channel.map(FileChannel.MapMode.READ_WRITE, 0, 3);
                if (args[0].equals("MAP_CLOSE")) { channel.close(); channel = null; }
                return Map.of("status", "OK", "mappingAlive", true, "writerChannelOpen", channel != null);
            case "MAP_WRITE":
                mapping.put(0, (byte)9); mapping.force();
                return Map.of("status", "OK", "mappingAlive", true, "wroteBytes", 1);
            case "TRY_WRITE":
                try (FileChannel writer = FileChannel.open(file(args[1]), StandardOpenOption.WRITE)) {
                    ByteBuffer bytes = ByteBuffer.wrap(new byte[]{9,9,9});
                    while (bytes.hasRemaining()) writer.write(bytes, bytes.position());
                    return Map.of("status", "OK", "writeHandleOpened", true, "wroteBytes", 3);
                }
            case "READ": return read(channel, Integer.parseInt(args[1]), Integer.parseInt(args[2]));
            case "PATH_READ":
                try (FileChannel source = FileChannel.open(file(args[1]), StandardOpenOption.READ)) {
                    var result = read(source, 0, 3);
                    Object key = Files.readAttributes(file(args[1]), BasicFileAttributes.class).fileKey();
                    result.put("pathFileKeyHash", key == null ? null : digest(key.toString().getBytes(StandardCharsets.UTF_8)));
                    return result;
                }
            case "RENAME": Files.move(file(args[1]), file(args[2])); return Map.of("status", "OK");
            case "DELETE": Files.delete(file(args[1])); return Map.of("status", "OK");
            case "REPLACE":
                Files.move(file(args[1]), file(args[2]), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return Map.of("status", "OK");
            case "LINK":
                Files.createLink(file(args[1]), file(args[2]));
                return Map.of("status", "OK", "sameFile", Files.isSameFile(file(args[1]), file(args[2])));
            case "CLOSE":
                if (channel != null) channel.close();
                token = false;
                return Map.of("status", "OK", "tokenValid", false);
            default: throw new IllegalArgumentException("정의하지 않은 TEST 명령입니다.");
        }
    }
    private static String json(Map<String,Object> data) {
        StringBuilder out = new StringBuilder("{");
        data.forEach((key,value) -> {
            if (out.length() > 1) out.append(',');
            out.append('"').append(key).append("\":");
            if (value == null || value instanceof Number || value instanceof Boolean) out.append(value);
            else out.append('"').append(value.toString().replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        });
        return out.append('}').toString();
    }
    private void reply(int sequence, Map<String,Object> value) throws IOException {
        Path staged = root.resolve(actor + "-reply.tmp");
        Files.writeString(staged, json(value));
        Files.move(staged, root.resolve(actor + "-reply-" + sequence + ".json"), StandardCopyOption.ATOMIC_MOVE);
    }
    private void await(Path path) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!Files.exists(path)) {
            if (System.nanoTime() > deadline) throw new IOException("소유 handshake 제한 시간을 넘었습니다.");
            Thread.sleep(5);
        }
    }
    private void run(Path expectedHome) throws Exception {
        await(root.resolve(actor + "-permit"));
        reply(0, Map.of("status", "READY", "pid", ProcessHandle.current().pid(),
                "startEpochMillis", ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli(),
                "javaHomeMatches", Path.of(System.getProperty("java.home")).toRealPath().equals(expectedHome.toRealPath()),
                "vendor", System.getProperty("java.vendor"), "runtimeVersion", System.getProperty("java.runtime.version"),
                "arch", System.getProperty("os.arch"), "provider", root.getFileSystem().provider().getClass().getName(),
                "filesystem", Files.getFileStore(root).type()));
        for (int sequence = 1; ; sequence++) {
            Path request = root.resolve(actor + "-request-" + sequence);
            await(request);
            String[] args = Files.readString(request).split("\\t");
            if (args[0].equals("EXIT")) { reply(sequence, Map.of("status", "EXIT")); return; }
            Map<String,Object> result;
            try { result = command(args); }
            catch (UnsupportedOperationException failure) { result = Map.of("status", "UNSUPPORTED", "errorType", failure.getClass().getSimpleName()); }
            catch (IOException failure) { result = Map.of("status", "DENIED", "errorType", failure.getClass().getSimpleName()); }
            reply(sequence, result);
        }
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]).toRealPath();
        if (!Files.readString(root.resolve(".c1-owned")).equals(args[3])) throw new IOException("소유 marker가 다릅니다.");
        ReadHandleActor instance = new ReadHandleActor(root, args[1]);
        try { instance.run(Path.of(args[2])); }
        finally { if (instance.channel != null) instance.channel.close(); instance.token = false; }
    }
}
