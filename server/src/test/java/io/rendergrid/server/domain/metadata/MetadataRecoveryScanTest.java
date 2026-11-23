package io.rendergrid.server.domain.metadata;

import io.rendergrid.server.common.config.MetadataQueueProperties;
import io.rendergrid.server.domain.metadata.repository.MetadataAnalysisRepository;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisService;
import io.rendergrid.server.domain.metadata.service.MetadataAnalysisWorker;
import io.rendergrid.server.domain.project.service.ProjectAnalysisUseService;
import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MetadataRecoveryScanTest {
    private final MetadataAnalysisRepository metadataAnalysisRepository = mock(MetadataAnalysisRepository.class);
    private final MetadataAnalysisService metadataAnalysisService = mock(MetadataAnalysisService.class);
    private final ProjectAnalysisUseService projectAnalysisUseService = mock(ProjectAnalysisUseService.class);
    private MetadataAnalysisWorker worker;

    @AfterEach void stop() { if (worker != null) worker.destroy(); }

    @Test void unlinkedFailureStillRecoversOtherAnalysesAndUsesOnlyKnownFreeSlot() throws Exception {
        doThrow(new IOException("사용 기록 복구 실패 주입")).when(projectAnalysisUseService).recoverUnlinked();
        when(metadataAnalysisRepository.running(0, 64)).thenReturn(List.of(7L));
        when(metadataAnalysisRepository.occupiedSlots(anySet())).thenReturn(1L);
        when(metadataAnalysisRepository.pending(any(), eq(1))).thenReturn(List.of(8L));
        var executed = new CountDownLatch(1);
        doAnswer(call -> { executed.countDown(); return null; }).when(metadataAnalysisService).execute(8L);
        // 이미 설정된 두 슬롯 중 실패 기록이 하나를 유지하고 나머지 하나만 사용할 수 있는 상황이다.
        worker = new MetadataAnalysisWorker(metadataAnalysisRepository, metadataAnalysisService, projectAnalysisUseService,
                new MetadataQueueProperties(2), Clock.systemUTC());
        worker.scan();
        verify(metadataAnalysisService).recover(7L);
        verify(metadataAnalysisRepository).occupiedSlots(anySet());
        assertTrue(executed.await(5, TimeUnit.SECONDS));
        verify(metadataAnalysisRepository).pending(any(), eq(1));
    }

    @Test void unlinkedFailureKeepsUnconfirmedRecordInDefaultOccupiedSlot() throws Exception {
        doThrow(new IOException("사용 기록 복구 실패 주입")).when(projectAnalysisUseService).recoverUnlinked();
        when(metadataAnalysisRepository.running(0, 64)).thenReturn(List.of(7L));
        when(metadataAnalysisRepository.occupiedSlots(anySet())).thenReturn(1L);
        worker = new MetadataAnalysisWorker(metadataAnalysisRepository, metadataAnalysisService, projectAnalysisUseService,
                new MetadataQueueProperties(1), Clock.systemUTC());
        worker.scan();
        verify(metadataAnalysisService).recover(7L);
        verify(metadataAnalysisRepository).occupiedSlots(anySet());
        verify(metadataAnalysisRepository, never()).pending(any(), anyInt());
        verify(metadataAnalysisService, never()).execute(anyLong());
    }

    @Test void unreadableSlotCountDoesNotAllowSubmissionAfterRecoveryError() throws Exception {
        doThrow(new IOException("사용 기록 복구 실패 주입")).when(projectAnalysisUseService).recoverUnlinked();
        when(metadataAnalysisRepository.running(0, 64)).thenReturn(List.of(7L));
        when(metadataAnalysisRepository.occupiedSlots(anySet())).thenThrow(new IllegalStateException("DB 조회 실패 주입"));
        worker = new MetadataAnalysisWorker(metadataAnalysisRepository, metadataAnalysisService, projectAnalysisUseService,
                new MetadataQueueProperties(1), Clock.systemUTC());
        worker.scan();
        verify(metadataAnalysisService).recover(7L);
        verify(metadataAnalysisRepository).occupiedSlots(anySet());
        verify(metadataAnalysisRepository, never()).pending(any(), anyInt());
        verify(metadataAnalysisService, never()).execute(anyLong());
    }
}
