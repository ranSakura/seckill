package com.example.seckill.common;

import org.slf4j.MDC;

/**
 * 请求链路追踪上下文。
 *
 * <p>TraceIdFilter 将追踪号放入 MDC，日志模板通过 %X{traceId} 自动输出，
 * 统一响应通过 {@link #currentTraceId()} 将同一个追踪号返回给调用方。</p>
 */
public final class TraceContext {

    /** 调用方可以传入的追踪号请求头，也是响应头名称。 */
    public static final String TRACE_ID_HEADER = "X-Trace-Id";

    /** MDC 中的键名，与日志模板中的 %X{traceId} 保持一致。 */
    public static final String MDC_KEY = "traceId";

    private TraceContext() {
    }

    public static String currentTraceId() {
        return MDC.get(MDC_KEY);
    }
}
