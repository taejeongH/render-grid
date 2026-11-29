package io.rendergrid.server.integration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class WorkerRestartSafetyTest {
    @Test void permitsOnlyKnownConsoleHelpersAfterRenderAndServerStop(){
        assertTrue(WorkerRestartSafety.allowed(true,true,List.of()));
        assertTrue(WorkerRestartSafety.allowed(true,true,List.of(new WorkerRestartSafety.Child(1,Instant.EPOCH,"conhost.exe"))));
        assertTrue(WorkerRestartSafety.allowed(true,true,List.of(new WorkerRestartSafety.Child(1,Instant.EPOCH,"OpenConsole.exe"))));
    }
    @Test void unknownOrBlenderOrLiveRenderAndMissingStopRemainBlocked(){
        assertFalse(WorkerRestartSafety.renderStopped(-1,null));
        assertFalse(WorkerRestartSafety.allowed(false,true,List.of()));assertFalse(WorkerRestartSafety.allowed(true,false,List.of()));
        for(var child:List.of(new WorkerRestartSafety.Child(1,Instant.EPOCH,"blender.exe"),new WorkerRestartSafety.Child(1,Instant.EPOCH,"java.exe"),new WorkerRestartSafety.Child(1,Instant.EPOCH,null),new WorkerRestartSafety.Child(1,null,"conhost.exe"))){
            assertFalse(WorkerRestartSafety.allowed(true,true,List.of(child)));
        }
    }
}
