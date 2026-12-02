package io.rendergrid.server.diagnostics;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Worker 실제 프로세스 대신 호출 대역으로 초기 슬롯 계약만 검사한다. */
class MultipartSmokePreparationTest {
    @Test void register_then_idle_heartbeat_before_returning()throws Exception{
        var worker=mock(HttpResultTransferProbe.Worker.class);
        when(worker.call(eq("register"),any(),any(),any())).thenReturn(7L);
        assertEquals(7L,MultipartServerSmoke.registerReady(worker));
        var order=inOrder(worker);
        order.verify(worker).call(eq("register"),any(),eq(1),eq(1024L*1024*1024));
        order.verify(worker).call(eq("heartbeat"),any(),eq(7L),eq(List.of()),isNull(),isNull());
        order.verifyNoMoreInteractions();
    }
    @Test void failed_register_does_not_report_heartbeat()throws Exception{
        var worker=mock(HttpResultTransferProbe.Worker.class);
        when(worker.call(eq("register"),any(),any(),any())).thenThrow(new IllegalStateException("등록 대역 실패"));
        assertThrows(IllegalStateException.class,()->MultipartServerSmoke.registerReady(worker));
        verify(worker,never()).call(eq("heartbeat"),any(),any(),any(),any(),any());
    }
    @Test void failed_first_heartbeat_prevents_preparation_success()throws Exception{
        var worker=mock(HttpResultTransferProbe.Worker.class);
        when(worker.call(eq("register"),any(),any(),any())).thenReturn(7L);
        doThrow(new IllegalStateException("슬롯 보고 대역 실패")).when(worker).call(eq("heartbeat"),any(),any(),any(),any(),any());
        assertThrows(IllegalStateException.class,()->MultipartServerSmoke.registerReady(worker));
    }
    @Test void cancelled_ack_is_required_for_fixture_deletion()throws Exception{
        var worker=mock(HttpResultTransferProbe.Worker.class);MultipartServerSmoke.workerId=7;
        when(worker.call(eq("cancelled"),any(),eq(2L),eq(7L))).thenReturn("CANCELLED");
        MultipartServerSmoke.confirmFixtureCancellation(worker,2);
        verify(worker).call(eq("cancelled"),any(),eq(2L),eq(7L));
    }
    @Test void missing_cancelled_ack_cannot_be_claimed_as_deletable()throws Exception{
        var worker=mock(HttpResultTransferProbe.Worker.class);MultipartServerSmoke.workerId=7;
        when(worker.call(eq("cancelled"),any(),eq(2L),eq(7L))).thenReturn("ALREADY_COMPLETED");
        assertThrows(IllegalStateException.class,()->MultipartServerSmoke.confirmFixtureCancellation(worker,2));
    }
    @Test void cancelling_job_is_not_a_terminal_deletion_fixture(){
        var jdbc=mock(JdbcTemplate.class);MultipartServerSmoke.jdbc=jdbc;
        when(jdbc.queryForMap(anyString(),eq(1L),eq(2L))).thenReturn(Map.of("job_status","CANCELLING","task_status","RUNNING","attempt_status","RUNNING"));
        assertThrows(IllegalStateException.class,()->MultipartServerSmoke.terminal(1,2));
    }
    @Test void all_three_cancelled_states_are_required_before_deletion(){
        var jdbc=mock(JdbcTemplate.class);MultipartServerSmoke.jdbc=jdbc;
        when(jdbc.queryForMap(anyString(),eq(1L),eq(2L))).thenReturn(Map.of("job_status","CANCELLED","task_status","CANCELLED","attempt_status","CANCELLED"));
        assertEquals("CANCELLED",MultipartServerSmoke.terminal(1,2).get("job_status"));
    }
}
