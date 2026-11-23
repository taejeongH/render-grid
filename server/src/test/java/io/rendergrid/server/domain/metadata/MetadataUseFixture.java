package io.rendergrid.server.domain.metadata;

import io.rendergrid.server.domain.project.service.ProjectAnalysisUseService;
import java.io.IOException;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** DB를 사용하지 않는 분석기 단위·Blender 테스트에서 사용 기록만 대체한다. 삭제 경합은 PostgreSQL로 검증한다. */
final class MetadataUseFixture {
    private MetadataUseFixture() {}
    static ProjectAnalysisUseService create() {
        var service = mock(ProjectAnalysisUseService.class);
        var session = mock(ProjectAnalysisUseService.Session.class);
        when(service.open(anyLong())).thenReturn(session);
        try { when(session.launch(any())).thenAnswer(invocation -> ((ProcessBuilder) invocation.getArgument(0)).start()); }
        catch (IOException failure) { throw new IllegalStateException(failure); }
        return service;
    }
}
