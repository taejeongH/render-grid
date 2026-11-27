package io.rendergrid.spike;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProbeSafetyTest {
    @Test void headErrorWithoutCodeIsRecordedAsUnknown() {
        assertEquals("UNKNOWN", S3Probe.safeCode(null));
        assertEquals("REDACTED", S3Probe.safeCode("unsafe?signature=private"));
    }
    @Test void rejectsNonLoopbackOrNonDedicatedBucket() {
        assertThrows(IllegalArgumentException.class, () -> new S3Probe(URI.create("http://example.com:8333"), "issue145-" + "a".repeat(32), Path.of("unused"), "unused", "unused"));
        assertThrows(IllegalArgumentException.class, () -> new S3Probe(URI.create("http://127.0.0.1:8333"), "existing", Path.of("unused"), "unused", "unused"));
    }
    @Test void serializesOnlySuppliedEvidenceAndEscapesStrings() {
        assertEquals("{\"a\":[\"quote\\\"\\n\",2,true]}", S3Probe.json(Map.of("a", List.of("quote\"\n", 2, true))));
    }
    @Test void hashIsDeterministicAndNotAnEtagAssumption() throws Exception {
        assertEquals(64, S3Probe.sha(S3Probe.bytes(1024, 1)).length());
        assertEquals(S3Probe.sha(S3Probe.bytes(1024, 1)), S3Probe.sha(S3Probe.bytes(1024, 1)));
        assertNotEquals(S3Probe.sha(S3Probe.bytes(1024, 1)), S3Probe.sha(S3Probe.bytes(1024, 2)));
    }
}
