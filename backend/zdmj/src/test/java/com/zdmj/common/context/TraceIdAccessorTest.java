package com.zdmj.common.context;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ContextSnapshotFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class TraceIdAccessorTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void 服务加载注册_作用域恢复追踪字段且保留其他日志字段() {
        assertThat(ContextRegistry.getInstance().getThreadLocalAccessors())
                .filteredOn(accessor -> accessor.key().equals(TraceIdAccessor.KEY))
                .singleElement().isInstanceOf(TraceIdAccessor.class);
        MDC.put(TraceIdAccessor.KEY, "request-trace");
        var snapshot = ContextSnapshotFactory.builder().build().captureAll();
        MDC.put(TraceIdAccessor.KEY, "worker-trace");
        MDC.put("other", "preserved");
        MDC.put("traceId", "otel-trace");
        MDC.put("spanId", "otel-span");

        try (var scope = snapshot.setThreadLocals()) {
            assertThat(MDC.get(TraceIdAccessor.KEY)).isEqualTo("request-trace");
            assertThat(MDC.get("other")).isEqualTo("preserved");
            assertThat(MDC.get("traceId")).isEqualTo("otel-trace");
            assertThat(MDC.get("spanId")).isEqualTo("otel-span");
        }

        assertThat(MDC.get(TraceIdAccessor.KEY)).isEqualTo("worker-trace");
        assertThat(MDC.get("other")).isEqualTo("preserved");
        MDC.remove(TraceIdAccessor.KEY);
        try (var scope = snapshot.setThreadLocals()) {
            assertThat(MDC.get(TraceIdAccessor.KEY)).isEqualTo("request-trace");
        }
        assertThat(MDC.get(TraceIdAccessor.KEY)).isNull();
    }
}
