package com.zdmj.agentService.tools;

import com.zdmj.common.context.CurrentActor;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.util.Assert;

/**
 * 统一管理 Agent 工具的调用限制、身份绑定和执行日志，子类只负责执行具体业务。
 *
 * @param <T> 返回给模型的业务结果类型
 */
@Slf4j
public abstract class AgentTool<T> {

    // 工具名称
    private final String name;
    // 工具描述
    private final String description;
    // 每次对话允许的最大调用次数
    private final int maxCallsPerRound;
    // 最大允许等待时间
    private final Duration maxWaitTime;

    /**
     * 创建可在多轮回答间复用的工具定义。
     *
     * @param name 模型调用的工具名称
     * @param description 用途和调用条件
     * @param maxCallsPerRound 每轮最大调用次数，必须为正数
     * @param maxWaitTime 单次最长等待时间，必须为正值
     */
    protected AgentTool(String name, String description, int maxCallsPerRound, Duration maxWaitTime) {
        Assert.hasText(name, "工具名称不能为空");
        Assert.hasText(description, "工具用途说明不能为空");
        Assert.isTrue(maxCallsPerRound > 0, "每轮最大调用次数必须为正数");
        Assert.isTrue(maxWaitTime.isPositive(), "最长等待时间必须为正值");
        this.name = name;
        this.description = description;
        this.maxCallsPerRound = maxCallsPerRound;
        this.maxWaitTime = maxWaitTime;
    }

    /**
     * 为本轮回答创建独立计数的无参工具，身份仅由服务端提供。
     *
     * @param actor 当前已认证操作者
     * @return 本轮模型可用的工具回调
     */
    public final ToolCallback bind(CurrentActor actor) {
        Objects.requireNonNull(actor, "当前操作者不能为空");
        AtomicInteger calls = new AtomicInteger();
        return FunctionToolCallback.builder(name, () -> execute(actor, calls.incrementAndGet()))
                .description(description).build();
    }

    /**
     * 按当前用户的权限执行业务操作。
     *
     * @param actor 本轮绑定的操作者
     * @return 工具业务结果
     */
    protected abstract T invoke(CurrentActor actor);

    /**
     * 在本轮额度和单次等待时间内调用工具，记录结果并向调用方传播失败。
     *
     * @param actor 本轮绑定的操作者
     * @param attempt 本轮第几次请求该工具，从 1 开始
     * @return 成功执行的业务结果
     */
    private T execute(CurrentActor actor, int attempt) {
        long start = System.nanoTime();
        String status = "FAILED";
        FutureTask<T> task = new FutureTask<>(() -> invoke(actor));
        try {
            // 1.失败和超时同样消耗本轮额度
            if (attempt > maxCallsPerRound) {
                status = "LIMIT_EXCEEDED";
                throw new IllegalStateException("工具本轮调用次数已达上限：" + name);
            }
            // 2.限制等待时间，超时或中断时通知业务线程停止
            Thread.startVirtualThread(task);
            T result = task.get(maxWaitTime.toNanos(), TimeUnit.NANOSECONDS);
            status = "SUCCESS";
            return result;
        } catch (TimeoutException exception) {
            status = "TIMEOUT";
            task.cancel(true);
            throw new IllegalStateException("工具调用超过最长等待时间：" + name, exception);
        } catch (InterruptedException exception) {
            status = "INTERRUPTED";
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("工具调用被中断：" + name, exception);
        } catch (ExecutionException exception) {
            throw switch (exception.getCause()) {
                case RuntimeException failure -> failure;
                case Error error -> throw error;
                default -> new IllegalStateException("工具执行失败：" + name, exception.getCause());
            };
        } finally {
            log.info("Agent工具调用 tool={} userId={} attempt={} status={} elapsedMs={}",
                    name, actor.userId(), attempt, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }
}
