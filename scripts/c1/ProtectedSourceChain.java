import com.sun.nio.file.ExtendedOpenOption;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** 제품 클래스가 아닌, 한 프로세스의 단일 handle 수명만 모델링하는 TEST다. */
public final class ProtectedSourceChain {
    interface ProtectedSource extends AutoCloseable {
        long size() throws IOException;
        InputStream range(long offset, long count) throws IOException;
        boolean valid();
        @Override void close() throws IOException;
    }

    static final class GuardedSource implements ProtectedSource {
        private final FileChannel channel;
        private final AtomicLong reads = new AtomicLong();
        private final AtomicLong bytes = new AtomicLong();
        private final String session = UUID.randomUUID().toString();
        GuardedSource(Path file) throws IOException {
            channel = FileChannel.open(file, StandardOpenOption.READ,
                    ExtendedOpenOption.NOSHARE_WRITE, ExtendedOpenOption.NOSHARE_DELETE);
        }
        private void requireOpen() throws ClosedChannelException {
            if (!channel.isOpen()) throw new ClosedChannelException();
        }
        public long size() throws IOException { requireOpen(); return channel.size(); }
        public boolean valid() { return channel.isOpen(); }
        public InputStream range(long offset, long count) throws IOException {
            long size = size();
            if (offset < 0 || count < 0 || offset > size || count > size-offset) {
                throw new IOException("TEST 범위가 원본을 벗어났습니다.");
            }
            return new InputStream() {
                private long position = offset;
                private long remaining = count;
                private boolean closed;
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
                }
                public int read(byte[] target, int start, int length) throws IOException {
                    Objects.checkFromIndexSize(start, length, target.length);
                    if (closed) throw new IOException("닫힌 TEST stream입니다.");
                    requireOpen();
                    if (length == 0) return 0;
                    if (remaining == 0) return -1;
                    int count = channel.read(ByteBuffer.wrap(target, start, (int)Math.min(length, remaining)), position);
                    if (count <= 0) throw new IOException("TEST 원본 범위를 진행하지 못했습니다.");
                    reads.incrementAndGet(); bytes.addAndGet(count);
                    position += count; remaining -= count;
                    return count;
                }
                public void close() { closed = true; }
            };
        }
        public void close() throws IOException { channel.close(); }
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static byte[] read(ProtectedSource source, long offset, int count) throws Exception {
        try (InputStream input = source.range(offset, count)) { return input.readAllBytes(); }
    }
    private static String whole(ProtectedSource source) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = source.range(0, source.size())) {
            byte[] buffer = new byte[16];
            for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    private static void requireClaim(ProtectedSource source, long size, String digest) throws Exception {
        if (source.size() != size || !whole(source).equals(digest)) throw new IOException("TEST 원본과 게시된 claim이 다릅니다.");
    }
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("TEST 바이트 또는 수명 조건이 다릅니다.");
    }
    private static void await(Path path) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!Files.exists(path)) {
            if (System.nanoTime() > deadline) throw new IOException("TEST permit 대기 시간을 넘었습니다.");
            Thread.sleep(5);
        }
    }
    private static String json(Object value) {
        if (value == null || value instanceof Number || value instanceof Boolean) return String.valueOf(value);
        if (value instanceof Map<?,?> map) {
            List<String> fields = new ArrayList<>();
            map.forEach((key, item) -> fields.add(json(key.toString())+":"+json(item)));
            return "{"+String.join(",", fields)+"}";
        }
        if (value instanceof List<?> list) return "["+String.join(",", list.stream().map(ProtectedSourceChain::json).toList())+"]";
        return "\""+value.toString().replace("\\", "\\\\").replace("\"", "\\\"")+"\"";
    }
    private static void save(Path root, String name, Map<String,Object> evidence) throws IOException {
        Path staged = root.resolve(name+".tmp");
        Files.writeString(staged, json(evidence));
        Files.move(staged, root.resolve(name+".json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]).toRealPath();
        if (!Files.readString(root.resolve(".source-chain-owned")).equals(args[1])) throw new IOException("소유 표식이 다릅니다.");
        await(root.resolve("permit"));
        save(root, "runtime", Map.of("pid", ProcessHandle.current().pid(),
                "startEpochMillis", ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli(),
                "vendor", System.getProperty("java.vendor"), "version", System.getProperty("java.runtime.version"),
                "provider", root.getFileSystem().provider().getClass().getName(), "filesystem", Files.getFileStore(root).type(),
                "javaHomeMatches", Path.of(System.getProperty("java.home")).toRealPath().equals(Path.of(args[2]).toRealPath())));
        await(root.resolve("execute"));
        Map<String,Object> evidence = new LinkedHashMap<>();
        List<Map<String,Object>> cases = new ArrayList<>(); evidence.put("cases", cases);
        GuardedSource source = null;
        try {
            ImageIO.setUseCache(false);
            BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
            image.setRGB(0, 0, 0xff336699);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            check(ImageIO.write(image, "PNG", encoded));
            byte[] expected = encoded.toByteArray();
            check(expected.length >= 3 && expected.length <= 65536);
            Path fixture = root.resolve("owned.png"); Files.write(fixture, expected);
            source = new GuardedSource(fixture);
            evidence.put("sessionToken", source.session); evidence.put("sourceFileOpenCount", 1);
            evidence.put("fixtureBytes", expected.length); evidence.put("fixtureSha256", sha(expected));
            requireClaim(source, expected.length, sha(expected));
            cases.add(Map.of("case", "claim_size_whole_sha", "status", "PASS"));
            try (InputStream bytes = source.range(0, source.size());
                 MemoryCacheImageInputStream input = new MemoryCacheImageInputStream(bytes)) {
                var readers = ImageIO.getImageReaders(input); check(readers.hasNext());
                ImageReader reader = readers.next();
                try {
                    check(reader.getFormatName().equalsIgnoreCase("PNG"));
                    reader.setInput(input, false, true);
                    BufferedImage decoded = reader.read(0);
                    check(decoded != null && decoded.getWidth() == 1 && decoded.getHeight() == 1 && decoded.getRGB(0,0) == 0xff336699);
                } finally { reader.dispose(); }
            }
            check(source.valid());
            cases.add(Map.of("case", "jdk_png_decode_same_handle", "status", "PASS", "productionValidatorCalled", false));
            int[] cuts = {0, 8, 33, expected.length};
            List<Map<String,Object>> parts = new ArrayList<>();
            ByteArrayOutputStream assembled = new ByteArrayOutputStream();
            for (int i = 0; i < 3; i++) {
                byte[] part = read(source, cuts[i], cuts[i+1]-cuts[i]);
                check(Arrays.equals(part, Arrays.copyOfRange(expected, cuts[i], cuts[i+1])));
                parts.add(Map.of("offset", cuts[i], "size", part.length, "sha256", sha(part)));
                assembled.write(part);
            }
            check(Arrays.equals(expected, assembled.toByteArray()));
            evidence.put("modelRanges", parts);
            cases.add(Map.of("case", "range_plan_digest_reassembly", "status", "PASS", "s3MultipartManifest", false));
            try (InputStream first = source.range(0, 5); InputStream second = source.range(3, 7)) {
                check(first.read() == (expected[0]&255));
                check(Arrays.equals(second.readNBytes(3), Arrays.copyOfRange(expected,3,6)));
                check(Arrays.equals(first.readAllBytes(), Arrays.copyOfRange(expected,1,5)));
                check(Arrays.equals(second.readAllBytes(), Arrays.copyOfRange(expected,6,10)));
            }
            cases.add(Map.of("case", "independent_cursors_interleaved", "status", "PASS"));
            GuardedSource shared = source;
            var pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch ready = new CountDownLatch(2), release = new CountDownLatch(1);
                var first = pool.submit(() -> { ready.countDown(); check(release.await(5, TimeUnit.SECONDS)); return read(shared,0,8); });
                var second = pool.submit(() -> { ready.countDown(); check(release.await(5, TimeUnit.SECONDS)); return read(shared,8,9); });
                check(ready.await(5,TimeUnit.SECONDS)); release.countDown();
                check(Arrays.equals(first.get(5,TimeUnit.SECONDS), Arrays.copyOfRange(expected,0,8)));
                check(Arrays.equals(second.get(5,TimeUnit.SECONDS), Arrays.copyOfRange(expected,8,17)));
            } finally {
                pool.shutdownNow(); check(pool.awaitTermination(5, TimeUnit.SECONDS));
            }
            cases.add(Map.of("case", "two_concurrent_positional_readers", "status", "PASS"));
            String firstDigest = sha(read(source, 8, 9)), replayDigest = sha(read(source, 8, 9));
            check(firstDigest.equals(replayDigest));
            cases.add(Map.of("case", "fresh_stream_resubscription_model", "status", "PASS", "httpPublisherCalled", false));
            InputStream cancelled = source.range(0, 3); cancelled.close();
            boolean denied = false;
            try { cancelled.read(); } catch (IOException expectedFailure) { denied = true; }
            check(denied && source.valid() && whole(source).equals(sha(expected)));
            cases.add(Map.of("case", "view_close_preserves_parent", "status", "PASS"));
            boolean wrongSize = false, wrongDigest = false;
            try { requireClaim(source, expected.length+1, sha(expected)); } catch (IOException expectedFailure) { wrongSize = true; }
            try { requireClaim(source, expected.length, "0".repeat(64)); } catch (IOException expectedFailure) { wrongDigest = true; }
            check(wrongSize && wrongDigest);
            cases.add(Map.of("case", "wrong_claim_rejected", "status", "PASS", "productionJournalCalled", false));
            boolean badRange = false;
            try { source.range(source.size(), 1); } catch (IOException expectedFailure) { badRange = true; }
            check(badRange);
            cases.add(Map.of("case", "out_of_bounds_rejected", "status", "PASS"));
            InputStream outstanding = source.range(0, 3);
            source.close(); check(!source.valid());
            boolean oldViewDenied = false, newViewDenied = false;
            try { outstanding.read(); } catch (ClosedChannelException expectedFailure) { oldViewDenied = true; }
            try { source.range(0,1); } catch (ClosedChannelException expectedFailure) { newViewDenied = true; }
            outstanding.close(); check(oldViewDenied && newViewDenied);
            cases.add(Map.of("case", "parent_close_revokes_views_and_token", "status", "PASS"));
            evidence.put("status", "PASS_MODEL_ONLY");
        } catch (UnsupportedOperationException failure) {
            evidence.put("status", "UNSUPPORTED"); evidence.put("failureType", failure.getClass().getSimpleName());
        } catch (Throwable failure) {
            evidence.put("status", "FAIL"); evidence.put("failureType", failure.getClass().getSimpleName());
            failure.printStackTrace();
        } finally {
            if (source != null) {
                source.close(); evidence.put("sourceClosed", !source.valid());
                evidence.put("logicalChannelReadBytes", source.bytes.get()); evidence.put("channelReadCalls", source.reads.get());
            }
            save(root, "chain-result", evidence);
        }
        if (!"PASS_MODEL_ONLY".equals(evidence.get("status"))) System.exit(1);
    }
}
