package io.rendergrid.server.domain.worker;

import io.rendergrid.server.domain.worker.service.WorkerDetectionScheduler;
import io.rendergrid.server.domain.worker.service.WorkerDetectionService;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;

class WorkerDetectionSchedulerTest {
    @Test
    void scansAfterReadyAndRetriesStartupQueryFailureOnNextTick() {
        WorkerDetectionService workerDetectionService = mock(WorkerDetectionService.class);
        WorkerDetectionScheduler scheduler = new WorkerDetectionScheduler(workerDetectionService, Clock.systemUTC());
        scheduler.scan();
        verifyNoInteractions(workerDetectionService);
        doThrow(new IllegalStateException("테스트용 DB 조회 실패")).doNothing().when(workerDetectionService).scan();
        scheduler.onReady();
        scheduler.scan();
        verify(workerDetectionService, times(2)).scan();
    }
}
