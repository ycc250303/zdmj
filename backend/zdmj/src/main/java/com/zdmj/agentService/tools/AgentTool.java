package com.zdmj.agentService.tools;

import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.zdmj.agentService.dto.ToolPreparation;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.conversationService.dto.ConversationConfig;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.util.JsonHelper;
import org.springframework.util.Assert;
import tools.jackson.databind.JsonNode;

/** 保存工具通用执行限制和参数校验规则，子类通过单个 @Tool 方法提供业务能力。 */
public abstract class AgentTool {

    private static final JsonHelper JSON = new JsonHelper();
    private final ToolCallback callback;
    private final Schema schema;
    private final int maxCallsPerRound;
    private final Duration maxWaitTime;

    /**
     * 创建工具定义，子类通过 ToolContext 获取身份。
     * @param maxCallsPerRound 每轮最大调用次数，必须为正数
     * @param maxWaitTime 单次最长等待时间，必须为正值
     */
    protected AgentTool(int maxCallsPerRound, Duration maxWaitTime) {
        Assert.isTrue(maxCallsPerRound > 0, "每轮最大调用次数必须为正数");
        Assert.isTrue(maxWaitTime.isPositive(), "最长等待时间必须为正值");
        var callbacks = ToolCallbacks.from(this);
        Assert.isTrue(callbacks.length == 1, "每个工具必须声明一个 @Tool 方法");
        this.callback = callbacks[0];
        this.schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                .getSchema(callback.getToolDefinition().inputSchema(), InputFormat.JSON);
        this.maxCallsPerRound = maxCallsPerRound;
        this.maxWaitTime = maxWaitTime;
    }

    /**
     * 准备本轮工具和环境信息，默认直接开放工具，需要额外资料的子类负责按权限读取。
     * @param actor 已认证操作者
     * @param config 本轮会话的检索范围
     * @return 仅本轮生效的工具可用性和环境信息
     */
    public ToolPreparation prepareContext(CurrentActor actor, ConversationConfig config) {
        return new ToolPreparation(true, "");
    }

    /**
     * 获取当前工具调用的服务端身份。
     * @param context 本轮工具上下文
     * @return 已认证的操作者
     */
    protected final CurrentActor actor(ToolContext context) {
        return ToolContextHelper.getMetadata(context, "actor", CurrentActor.class)
                .orElseThrow(() -> new IllegalStateException("工具上下文缺少有效的操作者"));
    }

    /**
     * 获取从子类注解生成的工具回调，由 ReactAgent 注入服务端上下文，无参数。
     * @return 缓存的工具回调
     */
    final ToolCallback callback() {
        return callback;
    }

    /**
     * 获取工具名称，无参数。
     * @return 注解声明的工具注册名称
     */
    final String name() {
        return callback.getToolDefinition().name();
    }

    /**
     * 判断本次调用是否在单工具额度内。
     * @param attempt 本轮调用序号
     * @return 是否允许执行
     */
    final boolean allows(int attempt) {
        return attempt <= maxCallsPerRound;
    }

    /**
     * 校验外部参数并生成展示快照，拒绝身份等未声明字段。
     * @param arguments 模型提供的 JSON 参数
     * @return 不含服务端上下文的参数映射，无参工具返回空映射
     */
    final Map<String, Object> params(String arguments) {
        var input = JSON.fromJson(arguments, JsonNode.class);
        Assert.isTrue(input != null && schema.validate(input).isEmpty(), "工具参数不符合声明：" + name());
        return Collections.unmodifiableMap(JSON.convertToMap(input));
    }

    /**
     * 在单次时限内等待任务，超时或中断时取消并传播原因。
     * @param task 当前执行任务
     * @param <R> 任务结果类型
     * @return 业务或框架调用结果
     * @throws TimeoutException 超过最长等待时间
     * @throws InterruptedException 等待线程被中断
     */
    final <R> R run(FutureTask<R> task) throws TimeoutException, InterruptedException {
        Thread.startVirtualThread(task);
        try {
            return task.get(maxWaitTime.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException failure) {
            task.cancel(true);
            throw failure;
        } catch (ExecutionException failure) {
            throw switch (failure.getCause()) {
                case RuntimeException cause -> cause;
                case Error error -> throw error;
                default -> new IllegalStateException("工具执行失败：" + name(), failure.getCause());
            };
        }
    }
}
