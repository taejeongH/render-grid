package io.rendergrid.server.domain.task;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.task.dto.ExecutionReportRequest;
import io.rendergrid.server.domain.task.dto.FailAttemptRequest;
import io.rendergrid.server.domain.task.dto.MemoryUsage;
import io.rendergrid.server.domain.worker.dto.RegisterWorkerRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class MemoryUsageTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test void legacyPayloadsRemainValidButOomRequiresCompleteEvidence() {
        assertNull(mapper.readValue("{\"failureReason\":\"RENDER_ERROR\"}", FailAttemptRequest.class).memoryUsage());
        assertNull(mapper.readValue("{\"name\":\"old-worker\"}", RegisterWorkerRequest.class).renderMemoryLimitBytes());
        assertThrows(BusinessException.class, () -> new FailAttemptRequest("MEMORY_LIMIT_EXCEEDED", null));
        assertThrows(BusinessException.class, () -> new FailAttemptRequest("MEMORY_LIMIT_EXCEEDED", null, new MemoryUsage(1024, 500, 0, 1)));
        var usage = new MemoryUsage(1024, 1100, 1, 1);
        assertEquals(usage, new ExecutionReportRequest(1L, 137, "MEMORY_LIMIT_EXCEEDED", null, usage).memoryUsage());
    }

    @Test void evidenceMustContainExactNonnegativeIntegers() {
        for (String evidence : new String[]{"{}", "{\"limitBytes\":1,\"peakBytes\":2,\"oomCount\":1.5,\"oomKillCount\":1}",
                "{\"limitBytes\":1,\"peakBytes\":-2,\"oomCount\":1,\"oomKillCount\":1}"}) {
            assertThrows(Exception.class, () -> mapper.readValue("{\"failureReason\":\"MEMORY_LIMIT_EXCEEDED\",\"memoryUsage\":" + evidence + "}", FailAttemptRequest.class));
        }
    }
}
