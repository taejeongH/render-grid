package io.rendergrid.server.common.config;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.function.Supplier;
import java.util.Optional;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 명시적으로 켠 TEST 실행에서만 작은 구조화 이벤트를 남긴다. 인증 정보와 SQL 파라미터는 받지 않는다. */
public final class TestPerformanceEvents {
    private static final boolean ENABLED = "true".equals(System.getenv("RENDERGRID_TEST_PERFORMANCE"));
    private static final class EnabledResources {
        private static final JsonMapper MAPPER = JsonMapper.builder().build();
    }
    private TestPerformanceEvents() {}
    public static boolean enabled() { return ENABLED; }

    /** DB 필드의 작성 시각 대신 실제 commit 이후 관측 이벤트를 연결한다. */
    public static void afterCommit(String event, Object... fields) {
        if (!ENABLED) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { record(event, fields); }
        });
    }

    public static void record(String event, Object... fields) {
        if (!ENABLED) return;
        var values = new LinkedHashMap<String, Object>();
        values.put("event", event);
        values.put("at", Instant.now().toString());
        values.put("nano", System.nanoTime());
        for (int index = 0; index < fields.length; index += 2) values.put((String) fields[index], fields[index + 1]);
        LoggerFactory.getLogger(TestPerformanceEvents.class).info("RG_PERF {}", EnabledResources.MAPPER.writeValueAsString(values));
    }

    /** 호출자에서 트랜잭션 프록시 반환까지 재므로 commit을 포함하며 HTTP 대기는 포함하지 않는다. */
    public static <T> T assignment(String mode, Supplier<T> action) {
        if (!ENABLED) return action.get();
        long started = System.nanoTime();
        boolean succeeded = false;
        boolean empty = false;
        try {
            T result = action.get();
            empty = result instanceof Optional<?> optional && optional.isEmpty();
            succeeded = true;
            return result;
        } finally {
            record("assignment_transaction", "mode", mode, "success", succeeded,
                    "empty", empty, "durationNanos", System.nanoTime() - started);
        }
    }
}
