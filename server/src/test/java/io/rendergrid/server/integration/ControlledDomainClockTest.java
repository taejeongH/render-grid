package io.rendergrid.server.integration;

import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ControlledDomainClockTest {
    @Test void advancement_is_shared_by_zone_views_and_does_not_change_system_clock() {
        Instant before=Instant.now();var clock=new ControlledDomainClock(before);var view=clock.withZone(ZoneId.of("Asia/Seoul"));
        clock.advanceTo(before.plusSeconds(400));assertEquals(clock.instant(),view.instant());assertEquals(ZoneId.of("Asia/Seoul"),view.getZone());
        assertTrue(Instant.now().isBefore(clock.instant()));
    }
    @Test void backwards_or_missing_advancement_preserves_previous_time() {
        Instant start=Instant.parse("2026-12-03T00:00:00Z");var clock=new ControlledDomainClock(start);
        assertThrows(IllegalArgumentException.class,()->clock.advanceTo(start.minusNanos(1)));
        assertThrows(IllegalArgumentException.class,()->clock.advanceTo(null));assertEquals(start,clock.instant());
    }
}
