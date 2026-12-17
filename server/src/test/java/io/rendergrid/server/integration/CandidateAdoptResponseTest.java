package io.rendergrid.server.integration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CandidateAdoptResponseTest {
    @Test void onlyNewProcessCanForwardAgain() {
        var first = new CandidateRaceProxy.AdoptResponse();
        var second = new CandidateRaceProxy.AdoptResponse();
        String path = "/result-transfers/fixture/adopt";
        assertTrue(first.reserve(path));
        assertFalse(first.reserve(path));
        assertTrue(second.reserve(path));
        second.deliver.countDown();
        assertEquals(1, first.deliver.getCount());
        assertFalse(first.reserve("/result-transfers/other/adopt"));
        assertEquals(first.path.get(), second.path.get());
    }
}
