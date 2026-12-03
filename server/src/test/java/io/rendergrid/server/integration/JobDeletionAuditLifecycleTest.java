package io.rendergrid.server.integration;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** PG를 기동하지 않고 감사 수집의 성공·예외 후 같은 인스턴스를 다시 호출하는 경계만 검증한다. */
class JobDeletionAuditLifecycleTest {
    @Test void successful_collection_releases_current_record_and_does_not_collect_it_twice() {
        verifyRelease(false);
    }
    @Test void failed_collection_preserves_original_error_and_releases_current_record() {
        verifyRelease(true);
    }
    private void verifyRelease(boolean fail) {
        Object previousContext=ReflectionTestUtils.getField(JobDeletionIntegrationTest.class,"context");
        var fixtureContext=mock(ConfigurableApplicationContext.class);var jdbcTemplate=mock(JdbcTemplate.class);
        when(fixtureContext.getBean(JdbcTemplate.class)).thenReturn(jdbcTemplate);
        var counts=Map.<String,Object>of("jobs",0L,"tasks",0L,"attempts",0L,"transfers",0L);
        var originalFailure=new IllegalStateException("감사 조회 실패 대역");
        if(fail)when(jdbcTemplate.queryForMap(anyString())).thenThrow(originalFailure);
        else when(jdbcTemplate.queryForMap(anyString())).thenReturn(counts);
        var audit=new LinkedHashMap<String,Object>();audit.put("sourceBefore","기존 근거");
        var instance=new JobDeletionIntegrationTest();ReflectionTestUtils.setField(instance,"activeAudit",audit);
        try {
            ReflectionTestUtils.setField(JobDeletionIntegrationTest.class,"context",fixtureContext);
            if(fail)assertSame(originalFailure,assertThrows(IllegalStateException.class,instance::auditBeforeFixtureReset));
            else {instance.auditBeforeFixtureReset();assertEquals(counts,audit.get("remainingDomainRows"));}
            assertNull(ReflectionTestUtils.getField(instance,"activeAudit"));
            instance.auditBeforeFixtureReset();verify(jdbcTemplate,times(1)).queryForMap(anyString());
            assertEquals("기존 근거",audit.get("sourceBefore"));
            if(fail)assertFalse(audit.containsKey("remainingDomainRows"));
        } finally {ReflectionTestUtils.setField(JobDeletionIntegrationTest.class,"context",previousContext);}
    }
}
