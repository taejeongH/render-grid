package io.rendergrid.server.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class CandidateRenderEvidenceTest {
    @Test void completeEvidenceNeedsNoStdoutMarkerOrDecoder() {
        assertTrue(CandidateRenderEvidence.active(state("valid")));
    }
    @ParameterizedTest
    @ValueSource(strings={"status","notStarted","finished","stopped","journal","process","result","terminal","output"})
    void rejectsEachMissingOrTerminalPieceEvenIfOtherEvidenceLooksActive(String invalid) {
        assertFalse(CandidateRenderEvidence.active(state(invalid)));
    }
    private CandidateRenderEvidence.State state(String invalid) {
        return new CandidateRenderEvidence.State(invalid.equals("status")?"COMPLETED":"RUNNING",
                !invalid.equals("notStarted"),invalid.equals("finished"),invalid.equals("stopped"),
                invalid.equals("journal")?"PENDING":"RENDERING",!invalid.equals("process"),
                invalid.equals("result"),invalid.equals("terminal"),invalid.equals("output"));
    }
}
