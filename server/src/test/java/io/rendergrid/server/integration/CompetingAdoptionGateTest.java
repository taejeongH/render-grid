package io.rendergrid.server.integration;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CompetingAdoptionGateTest {
    @TempDir Path directory;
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
    @Test void blendPreflightOpensOnlyOwnedInputAndRecordsNoAbsolutePath() throws Exception {
        Path owned=Files.createDirectory(directory.resolve("owned")),input=owned.resolve("main.blend");Files.writeString(input,"small fixture");
        var result=ResultTransferPutIntegrationTest.checkedBlendInput(owned,input);
        assertEquals(true,result.get("openedSuccessfully"));assertEquals(Files.size(input),result.get("blendBytes"));assertFalse(result.toString().contains(directory.toString()));
        assertThrows(IOException.class,()->ResultTransferPutIntegrationTest.checkedBlendInput(owned,owned.resolve("missing.blend")));
        Path foreign=directory.resolve("foreign.blend");Files.writeString(foreign,"outside");assertThrows(IOException.class,()->ResultTransferPutIntegrationTest.checkedBlendInput(owned,foreign));
        assertTrue(ResultTransferPutIntegrationTest.legacyWindowsBlendLengthAllowed(259));assertFalse(ResultTransferPutIntegrationTest.legacyWindowsBlendLengthAllowed(260));
    }
}
