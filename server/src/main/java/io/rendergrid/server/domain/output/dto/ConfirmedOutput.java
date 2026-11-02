package io.rendergrid.server.domain.output.dto;

import java.time.Instant;
import java.util.Locale;

public record ConfirmedOutput(long id, int frameNumber, String fileFormat, long fileSize,
                              Instant createdAt, String storagePath) {
    public String fileName() { return "frame-" + frameNumber + "." + fileFormat.toLowerCase(Locale.ROOT); }
}
