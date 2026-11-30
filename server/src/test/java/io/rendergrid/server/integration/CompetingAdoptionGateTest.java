package io.rendergrid.server.integration;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompetingAdoptionGateTest {
    @Test void requiresTwoDifferentSourcesAndReleasesAllWithOneSignal() throws Exception {
        try(var gate=new CompetingAdoptionGate();var executor=Executors.newFixedThreadPool(3)){
            var a=executor.submit(()->gate.await("A"));var duplicate=executor.submit(()->gate.await("A"));
            Thread.sleep(30);assertThrows(IllegalStateException.class,gate::releaseTogether);
            var b=executor.submit(()->gate.await("B"));assertTrue(gate.bothArrived.await(2,TimeUnit.SECONDS));
            assertFalse(a.isDone());assertFalse(b.isDone());gate.releaseTogether();
            assertTrue(a.get(2,TimeUnit.SECONDS));assertTrue(duplicate.get(2,TimeUnit.SECONDS));assertTrue(b.get(2,TimeUnit.SECONDS));
        }
    }
    @Test void cleanupUnblocksMissingSourceWithoutPermissionToForward() throws Exception {
        try(var gate=new CompetingAdoptionGate();var executor=Executors.newSingleThreadExecutor()){
            var a=executor.submit(()->gate.await("A"));Thread.sleep(30);gate.close();assertFalse(a.get(2,TimeUnit.SECONDS));
        }
    }
}
