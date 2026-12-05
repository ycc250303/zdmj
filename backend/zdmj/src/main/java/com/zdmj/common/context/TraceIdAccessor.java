package com.zdmj.common.context;

import io.micrometer.context.ThreadLocalAccessor;
import org.slf4j.MDC;

/**
 * 在 Reactor Context 与日志 MDC 之间传递请求编号，由 ServiceLoader 注册。
 * 只维护追踪字段，执行范围结束后由上下文传播组件恢复原线程值。
 */
public final class TraceIdAccessor implements ThreadLocalAccessor<String> {

    public static final String KEY = "requestId";

    /**
     * 提供业务请求编号的上下文键，无输入参数。
     *
     * @return 与模型分布式追踪编号独立的业务请求键
     */
    @Override
    public Object key() {
        return KEY;
    }

    /**
     * 读取当前线程的业务请求编号，无输入参数。
     *
     * @return 请求编号，非请求线程允许为空
     */
    @Override
    public String getValue() {
        return MDC.get(KEY);
    }

    /**
     * 恢复当前执行范围的业务请求编号，无返回值。
     *
     * @param value 上下文传播组件保存的请求编号
     */
    @Override
    public void setValue(String value) {
        MDC.put(KEY, value);
    }

    /** 清除执行范围结束后的业务请求编号，无输入参数，无返回值。 */
    @Override
    public void setValue() {
        MDC.remove(KEY);
    }
}
