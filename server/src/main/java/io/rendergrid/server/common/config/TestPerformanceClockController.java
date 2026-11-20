package io.rendergrid.server.common.config;

import java.time.Instant;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** TEST 예비 실행에서 요청 왕복 구간으로 호스트와 서버의 UTC 차이를 제한한다. */
@RestController
@Profile("test")
public class TestPerformanceClockController {
    @GetMapping("/__test/performance/clock")
    public Map<String, String> clock() {
        return Map.of("at", Instant.now().toString());
    }
}
