package io.rendergrid.server.domain.output.dto;

import java.time.Instant;

public record OutputResponse(long id, int frameNumber, String fileFormat, long fileSize, Instant createdAt) {
    public static OutputResponse from(ConfirmedOutput output) {
        return new OutputResponse(output.id(), output.frameNumber(), output.fileFormat(), output.fileSize(), output.createdAt());
    }
}
