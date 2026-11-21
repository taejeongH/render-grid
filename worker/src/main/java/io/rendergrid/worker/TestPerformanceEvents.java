package io.rendergrid.worker;

import java.time.Instant;
import java.util.LinkedHashMap;
import tools.jackson.databind.json.JsonMapper;

/** TEST 실행에서만 수신부터 렌더 진입까지 기록한다. 복구 비밀값과 저널 본문은 출력하지 않는다. */
final class TestPerformanceEvents {
    private static final boolean ENABLED = "true".equals(System.getenv("RENDERGRID_TEST_PERFORMANCE"));
    private static final class EnabledResources {
        private static final JsonMapper MAPPER = JsonMapper.builder().build();
    }
    private TestPerformanceEvents() {}
    static boolean enabled() { return ENABLED; }
    static void record(String event, long attemptId) {
        if (!ENABLED) return;
        var values = new LinkedHashMap<String, Object>();
        values.put("event", event);
        values.put("at", Instant.now().toString());
        values.put("nano", System.nanoTime());
        values.put("attemptId", attemptId);
        System.out.println("RG_PERF " + EnabledResources.MAPPER.writeValueAsString(values));
    }
}
