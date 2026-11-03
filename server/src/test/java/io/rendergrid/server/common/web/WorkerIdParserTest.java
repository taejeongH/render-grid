package io.rendergrid.server.common.web;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class WorkerIdParserTest {
    @ParameterizedTest
    @ValueSource(strings = {"1", "01", "00000000000000000000001", "9223372036854775807", "09223372036854775807"})
    void acceptsPositiveLongWithLeadingZeros(String workerId) {
        assertEquals(Long.parseLong(workerId), WorkerIdParser.parse(workerId));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0", "000", "-1", "+1", " 1", "1 ", " ", "\t", "1\n", "1.0",
            "abc", "1a", "١", "１", "9223372036854775808", "999999999999999999999999"})
    void rejectsInvalidWorkerId(String workerId) {
        BusinessException failure = assertThrows(BusinessException.class, () -> WorkerIdParser.parse(workerId));
        assertSame(CommonErrorCode.INVALID_REQUEST, failure.getErrorCode());
    }
}
