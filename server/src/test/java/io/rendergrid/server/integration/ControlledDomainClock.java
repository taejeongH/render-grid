package io.rendergrid.server.integration;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** 운영 설정을 바꾸지 않고 기존 도메인 서비스에 주입하는 TEST 시계다. DB 시계는 변경하지 않는다. */
final class ControlledDomainClock extends Clock {
    private final AtomicReference<Instant> current;
    private final ZoneId zone;
    ControlledDomainClock(Instant initial) { this(new AtomicReference<>(Objects.requireNonNull(initial)), ZoneOffset.UTC); }
    private ControlledDomainClock(AtomicReference<Instant> current, ZoneId zone) { this.current=current;this.zone=zone; }
    void advanceTo(Instant next) {
        current.updateAndGet(previous -> {
            if(next==null || next.isBefore(previous))throw new IllegalArgumentException("TEST 시계는 뒤로 이동할 수 없습니다.");
            return next;
        });
    }
    @Override public Instant instant() { return current.get(); }
    @Override public ZoneId getZone() { return zone; }
    @Override public Clock withZone(ZoneId requested) { return new ControlledDomainClock(current,Objects.requireNonNull(requested)); }
}
