package io.rendergrid.server.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import static org.junit.jupiter.api.Assertions.*;

class ProjectUploadConfigurationTest {
    @Test
    void validatesPositiveLimitsAndUsesLongMultipartSizesWithDiskBuffering() {
        var properties = new ProjectUploadProperties(DataSize.ofGigabytes(5), DataSize.ofGigabytes(25), 10000);
        var multipart = new ProjectUploadConfiguration().multipartConfigElement(properties);
        assertEquals(5L * 1024 * 1024 * 1024, multipart.getMaxFileSize());
        assertEquals(multipart.getMaxFileSize() + 1024 * 1024, multipart.getMaxRequestSize());
        assertEquals(0, multipart.getFileSizeThreshold());
        assertThrows(IllegalArgumentException.class,
                () -> new ProjectUploadProperties(DataSize.ofBytes(0), DataSize.ofBytes(1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new ProjectUploadProperties(DataSize.ofBytes(1), DataSize.ofBytes(0), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new ProjectUploadProperties(DataSize.ofBytes(1), DataSize.ofBytes(1), 0));
    }
}
