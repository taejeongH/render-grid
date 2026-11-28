package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class S3PutGatewayTest {
    private S3PutProperties settings() {
        return new S3PutProperties(true, URI.create("http://127.0.0.1:9"), "us-east-1", "test-bucket",
                "temporary-access", "temporary-secret", Duration.ofSeconds(30), 1024);
    }
    @Test void disabledConfigurationRequiresNoCredentialAndRedactsSensitiveValues() {
        assertDoesNotThrow(() -> new S3PutProperties(false, null, null, null, null, null, null, 0));
        assertFalse(settings().toString().contains("temporary"));
        assertThrows(IllegalArgumentException.class, () -> new S3PutProperties(true, null, null, null, null, null, null, 0));
    }
    @Test void signsOnlyBoundPutWithoutNetworkAndDoesNotLogUrl() {
        var settings = settings();
        var transfer = new ResultTransfer(UUID.randomUUID(), 1, 2, 1, "b".repeat(64), ResultTransfer.Purpose.NORMAL,
                settings.bucket(), "server-generated-key", 3, "PNG", "a".repeat(64), Instant.now());
        var gateway = new S3PutGateway(settings);
        try {
            var response = gateway.presign(transfer);
            String checksum = Base64.getEncoder().encodeToString(HexFormat.of().parseHex("a".repeat(64)));
            assertTrue(response.requiredHeaders().entrySet().stream().anyMatch(e -> e.getKey().equalsIgnoreCase("x-amz-checksum-sha256") && e.getValue().contains(checksum)));
            assertTrue(response.requiredHeaders().entrySet().stream().anyMatch(e -> e.getKey().equalsIgnoreCase("content-type") && e.getValue().contains("image/png")));
            assertTrue(response.requiredHeaders().entrySet().stream().anyMatch(e -> e.getKey().equalsIgnoreCase("content-length") && e.getValue().contains("3")));
            assertFalse(response.toString().contains("http")); assertFalse(response.toString().contains("Signature"));
            assertEquals("PUT", response.mode());
        } finally { gateway.close(); }
    }
    @Test void authorizationBindsTargetAndDoesNotAuthorizeHeldOrMultipart() {
        var transfer = new ResultTransfer(UUID.randomUUID(), 1, 2, 1, "b".repeat(64), ResultTransfer.Purpose.NORMAL,
                "bucket", "key", 3, "PNG", "a".repeat(64), Instant.now());
        Instant now = Instant.now(), expires = now.plusSeconds(30);
        transfer.recordPutAuthorization("c".repeat(64), expires, now);
        assertEquals(expires, transfer.getUploadAuthorizedUntil());
        assertThrows(IllegalStateException.class, () -> transfer.recordPutAuthorization("d".repeat(64), expires, now));
        transfer.hold(now);
        assertThrows(IllegalStateException.class, () -> transfer.recordPutAuthorization("c".repeat(64), expires, now));
    }
    @Test void shorterReissueKeepsPreviousAuthorizationUpperBound() {
        var transfer = new ResultTransfer(UUID.randomUUID(), 1, 2, 1, "b".repeat(64), ResultTransfer.Purpose.NORMAL,
                "bucket", "key", 3, "PNG", "a".repeat(64), Instant.now());
        Instant now = Instant.now();
        transfer.recordPutAuthorization("c".repeat(64), now.plusSeconds(60), now);
        transfer.recordPutAuthorization("c".repeat(64), now.plusSeconds(31), now.plusSeconds(1));
        assertEquals(now.plusSeconds(60), transfer.getUploadAuthorizedUntil());
        assertEquals(now.plusSeconds(1), transfer.getUpdatedAt());
    }

}
