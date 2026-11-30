package io.rendergrid.server.integration;

import java.nio.charset.MalformedInputException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CandidateRenderEvidenceTest {
    @TempDir Path directory;
    @Test void unreadableEncodingDoesNotBecomeAnAbsentProgressMarker() throws Exception {
        Path log=directory.resolve("own.log");
        Files.writeString(log,"Blender\n");assertFalse(CandidateRenderEvidence.hasSampleLine(log));
        Files.writeString(log,"Sample 1/1024\n");assertTrue(CandidateRenderEvidence.hasSampleLine(log));
        Files.write(log,new byte[]{(byte)0xc3,0x28});assertThrows(MalformedInputException.class,()->CandidateRenderEvidence.hasSampleLine(log));
    }
}
