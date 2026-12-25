package com.example.seckill.common;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ResultTraceIdTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void successAndFailureFactoriesCarryCurrentTraceId() {
        MDC.put(TraceContext.MDC_KEY, "trace-id-12345678");

        Result<String> success = Result.success("ok");
        Result<Void> failure = Result.fail(ErrorCode.PARAM_ERROR);

        assertEquals("trace-id-12345678", success.getTraceId());
        assertEquals("trace-id-12345678", failure.getTraceId());
        assertEquals(ErrorCode.SUCCESS.getCode(), success.getCode());
        assertEquals(ErrorCode.PARAM_ERROR.getCode(), failure.getCode());
        assertNull(failure.getData());
    }
}
