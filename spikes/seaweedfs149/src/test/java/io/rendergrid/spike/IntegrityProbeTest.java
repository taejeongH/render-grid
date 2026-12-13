package io.rendergrid.spike;

import java.net.URI;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IntegrityProbeTest {
    @Test void neverExportsAuthorizationOrUrlHeaders() {
        assertFalse(IntegrityProbe.safeHeader("Authorization"));
        assertFalse(IntegrityProbe.safeHeader("X-Amz-Security-Token"));
        assertTrue(IntegrityProbe.safeHeader("X-Amz-Checksum-Sha256"));
        assertTrue(IntegrityProbe.safeHeader("x-amz-trailer"));
    }
    @Test void compositeIsNotTheWholeByteSha256() {
        byte[] a = S3Probe.bytes(1024, 1), b = S3Probe.bytes(1024, 2);
        assertNotEquals(IntegrityProbe.b64(IntegrityProbe.join(a, b)), IntegrityProbe.composite(a, b));
        assertTrue(IntegrityProbe.composite(a, b).endsWith("-2"));
        assertEquals(32, Base64.getDecoder().decode(IntegrityProbe.composite(a, b).replace("-2", "")).length);
    }
    @Test void acceptsOnlyDedicatedLoopbackBucket() {
        assertThrows(IllegalArgumentException.class, () -> new IntegrityProbe(URI.create("http://other:8333"), "issue149-" + "a".repeat(32), Path.of("unused")));
        assertThrows(IllegalArgumentException.class, () -> new IntegrityProbe(URI.create("http://127.0.0.1:8333"), "existing", Path.of("unused")));
    }
}
