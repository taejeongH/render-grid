package io.rendergrid.server.integration;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompetingAdoptionProbeTest {
    @Test void observesTwoEntriesAndReleasesFirstRealLockWithoutReplacingIt() throws Exception {
        try(var probe=new CompetingAdoptionProbe();var executor=Executors.newFixedThreadPool(2)){
            probe.arm();var a=executor.submit(()->invoke(probe,"A",1));assertTrue(probe.firstLocked.await(2,TimeUnit.SECONDS));
            var b=executor.submit(()->invoke(probe,"B",2));assertTrue(probe.bothEntered.await(2,TimeUnit.SECONDS));assertFalse(a.isDone());
            probe.releaseLock();assertEquals("A",a.get(2,TimeUnit.SECONDS));assertEquals("B",b.get(2,TimeUnit.SECONDS));assertEquals(2,probe.backends().size());
        }
    }
    @Test void missingSecondActorIsReleasedAsFailureOnCleanup() throws Exception {
        try(var probe=new CompetingAdoptionProbe();var executor=Executors.newSingleThreadExecutor()){
            probe.arm();var a=executor.submit(()->invoke(probe,"A",1));assertTrue(probe.firstLocked.await(2,TimeUnit.SECONDS));
            probe.close();assertThrows(Exception.class,()->a.get(2,TimeUnit.SECONDS));
        }
    }
    @Test void missingHarnessReleaseTimesOutInsteadOfKeepingTransactionForever() throws Exception {
        try(var probe=new CompetingAdoptionProbe();var executor=Executors.newSingleThreadExecutor()){
            probe.arm();var a=executor.submit(()->invoke(probe,"A",1));assertTrue(probe.firstLocked.await(2,TimeUnit.SECONDS));
            assertThrows(Exception.class,()->a.get(7,TimeUnit.SECONDS));
        }
    }
    private Object invoke(CompetingAdoptionProbe probe,String actor,int pid) throws Exception {
        try{return probe.around(actor,()->pid,()->actor);}catch(Throwable failure){if(failure instanceof Exception exception)throw exception;throw new AssertionError(failure);}
    }
}
