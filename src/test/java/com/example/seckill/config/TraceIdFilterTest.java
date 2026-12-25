package com.example.seckill.config;

import com.example.seckill.common.TraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TraceIdFilterTest {

    private final TraceIdFilter filter = new TraceIdFilter();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void validIncomingTraceIdIsReusedAndClearedAfterRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/activities");
        request.addHeader(TraceContext.TRACE_ID_HEADER, "client-trace-12345678");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> insideChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> insideChain.set(MDC.get(TraceContext.MDC_KEY)));

        assertEquals("client-trace-12345678", response.getHeader(TraceContext.TRACE_ID_HEADER));
        assertEquals("client-trace-12345678", insideChain.get());
        assertNull(MDC.get(TraceContext.MDC_KEY));
    }

    @Test
    void missingOrInvalidTraceIdGetsGenerated32HexId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/activities");
        request.addHeader(TraceContext.TRACE_ID_HEADER, "bad id");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> insideChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> insideChain.set(MDC.get(TraceContext.MDC_KEY)));

        String traceId = response.getHeader(TraceContext.TRACE_ID_HEADER);
        assertNotNull(traceId);
        assertTrue(traceId.matches("[0-9a-f]{32}"), "generated traceId must be 32 lowercase hex chars");
        assertEquals(traceId, insideChain.get());
        assertNull(MDC.get(TraceContext.MDC_KEY));
    }
}
