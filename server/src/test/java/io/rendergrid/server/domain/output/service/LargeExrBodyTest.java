package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.config.S3PreviewProperties;
import io.rendergrid.server.common.exception.BusinessException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.util.unit.DataSize;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import static org.junit.jupiter.api.Assertions.*;

// 독립 본문 검증은 LARGE_EXR_MIB와 아직 없는 data/body-<32자리 소문자 UUID> 절대 경로를 지정한다.
// TEST_RUN_ROOT를 지정한 뒤 :server:test --tests "*LargeExrBodyTest" --rerun 으로 실행한다.
@EnabledIfEnvironmentVariable(named = "LARGE_EXR_MIB", matches = "512|1024")
class LargeExrBodyTest {
    @Test void exactAndExtraByte() throws Exception {
        long limit = Long.parseLong(System.getenv("LARGE_EXR_MIB")) << 20;
        String configured = System.getenv("TEST_RUN_ROOT");
        if (configured == null || configured.isBlank() || System.getenv("EXR_OWNER") != null)
            throw new IllegalArgumentException("독립 검증에 사용할 신규 TEST_RUN_ROOT가 필요합니다.");
        Path root = Path.of(configured);
        Path data = Path.of("../data").toAbsolutePath().normalize();
        if (!data.equals(root.getParent()) || !root.getFileName().toString().matches("body-[a-f0-9]{32}"))
            throw new IllegalArgumentException("전용 본문 검증 경로가 아닙니다.");
        Files.createDirectories(data);
        if (!data.toRealPath().equals(data)) throw new IllegalArgumentException("링크 경로를 사용할 수 없습니다.");
        Files.createDirectory(root);
        var settings = new S3PreviewProperties(DataSize.ofBytes(limit), 1, DataSize.ofGigabytes(2),
                DataSize.ofGigabytes(2), DataSize.ofMegabytes(512), Duration.ofSeconds(120));
        var cache = new S3PreviewCache(new RenderGridProperties(root, root, root, "blender"), settings);
        cache.initialize();
        for (long length : new long[]{limit, limit + 1}) {
            class Body extends InputStream {
                long received;
                boolean aborted;
                @Override public int read() { throw new AssertionError(); }
                @Override public int read(byte[] b, int offset, int n) {
                    if (received == length) return -1;
                    int count = (int) Math.min(n, length - received);
                    received += count;
                    return count;
                }
            }
            var body = new Body();
            var stream = new ResponseInputStream<>("fixture",
                    AbortableInputStream.create(body, () -> body.aborted = true));
            assertTrue(Files.getFileStore(root).getUsableSpace() > (5L << 30) + limit);
            long start = System.nanoTime();
            try (var work = cache.start(limit); stream) {
                Path file = work.directory.resolve("source.exr");
                var copy = new S3PreviewDownload(settings.downloadTimeout());
                if (length == limit) copy.run(() -> stream, file, limit, work);
                else assertThrows(BusinessException.class, () -> copy.run(() -> stream, file, limit, work));
                assertEquals(length, body.received);
                assertEquals(limit, Files.size(file));
                assertEquals(length > limit, body.aborted);
            }
            try (var paths = Files.list(root.resolve("s3-preview-staging"))) { assertEquals(0, paths.count()); }
            Files.writeString(root.resolve("body-" + length + ".txt"),
                    "received=" + body.received + " written=" + limit + " aborted=" + body.aborted
                    + " released=true ms=" + (System.nanoTime() - start)/1000000, StandardOpenOption.CREATE_NEW);
        }
        try (var probe = cache.start(limit)) { assertTrue(Files.exists(probe.directory)); }
    }
}
