package com.zdmj.agentService.tools;

import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import com.zdmj.agentService.api.AgentRequest;
import com.zdmj.agentService.api.ToolCallRecord;
import com.zdmj.agentService.enums.ToolCallStatus;
import com.zdmj.common.context.CurrentActor;
import io.micrometer.common.KeyValue;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.observation.DefaultToolCallingObservationConvention;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationDocumentation;

/** 每轮独立绑定工具和操作者，串行调度调用、限制总次数并发布执行记录。 */
@Slf4j
public final class AgentToolInterceptor extends ToolInterceptor {

    // 每次对话允许的最大工具调用次数
    private static final int MAX_CALLS = 6;
    private static final ContextSnapshotFactory SNAPSHOTS = ContextSnapshotFactory.builder().build();

    private final Long userId;
    private final Long conversationId;
    private final Consumer<ToolCallRecord> events;
    private final ObservationRegistry registry;
    private final Observation parent;
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();
    private final Map<String, Integer> attempts = new HashMap<>();
    private int total;
    private volatile boolean cancelled;
    private volatile FutureTask<ToolCallResponse> active;

    /**
     * 创建单轮 ReactAgent 工具拦截器，工具与额度仅对本轮有效。
     *
     * @param actor 已认证操作者
     * @param request 已校验归属的本轮输入
     * @param tools 本轮可用的工具定义
     * @param events 接收调用开始和终态快照的事件处理器
     * @param registry 工具追踪使用的应用观测注册器
     * @param parent 本轮生成观测，未启用观测时可以为空
     */
    public AgentToolInterceptor(CurrentActor actor, AgentRequest request, List<AgentTool> tools,
            Consumer<ToolCallRecord> events, ObservationRegistry registry, Observation parent) {
        this.userId = Objects.requireNonNull(actor, "当前操作者不能为空").userId();
        this.conversationId = request.conversationId();
        this.events = Objects.requireNonNull(events);
        this.registry = Objects.requireNonNull(registry);
        this.parent = parent;
        for (var tool : tools) {
            if (this.tools.putIfAbsent(tool.name(), tool) != null) {
                throw new IllegalArgumentException("工具名称重复：" + tool.name());
            }
        }
    }

    /**
     * 获取当前拦截器的注册名称，无参数。
     * @return ReactAgent 的拦截器名称
     */
    @Override
    public String getName() {
        return "agent-tools";
    }

    /**
     * 获取本轮允许注册的工具回调，无参数。
     * @return 仅包含本轮可用工具的回调列表
     */
    public List<ToolCallback> callbacks() {
        return tools.values().stream().map(AgentTool::callback).toList();
    }

    /**
     * 在每次工具调用前检查额度，执行失败时立即停止本轮调度。
     *
     * @param request 模型发出的单次工具请求
     * @param handler 框架工具处理器
     * @return 成功的工具响应
     */
    @Override
    public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
        var tool = tools.get(request.getToolName());
        if (tool == null) {
            throw new IllegalArgumentException("当前会话未开放该工具");
        }
        var context = ToolCallingObservationContext.builder()
                .toolDefinition(tool.callback().getToolDefinition())
                .toolCallId(request.getToolCallId()).toolCallArguments(request.getArguments()).build();
        return ToolCallingObservationDocumentation.TOOL_CALL
                .observation(null, new DefaultToolCallingObservationConvention(), () -> context, registry)
                .parentObservation(parent)
                .observe(() -> {
                    var response = execute(tool, request, handler, context);
                    context.setToolCallResult(response.getResult());
                    return response;
                });
    }

    /**
     * 同一轮按请求逐个占用额度并执行，超限、异常、取消均产生唯一终态。
     *
     * @param tool 工具定义
     * @param request 模型发出的单次工具请求
     * @param handler 框架工具处理器
     * @param context 当前工具调用观测，记录调用序号及是否实际执行
     * @return 执行结果
     */
    private synchronized ToolCallResponse execute(AgentTool tool, ToolCallRequest request, ToolCallHandler handler,
            ToolCallingObservationContext context) {
        int id = ++total;
        int attempt = attempts.merge(tool.name(), 1, Integer::sum);
        var executed = new AtomicBoolean();
        long started = System.nanoTime();
        ToolCallStatus status = ToolCallStatus.FAILED;
        Map<String, Object> params = Map.of();
        try {
            // 1.先登记任务再检查取消信号，避免错过并发取消
            var task = new FutureTask<>(SNAPSHOTS.captureAll().wrap(() -> {
                executed.set(true);
                return handler.call(request);
            }));
            active = task;
            if (cancelled) {
                throw new CancellationException("本轮工具执行已取消");
            }
            if (id > MAX_CALLS || !tool.allows(attempt)) {
                status = ToolCallStatus.LIMIT_EXCEEDED;
                throw new IllegalStateException(id > MAX_CALLS ? "本轮工具调用总次数已达上限"
                        : "工具本轮调用次数已达上限：" + tool.name());
            }
            // 2.仅将可展示的参数写入事件
            params = tool.params(request.getArguments());
            events.accept(new ToolCallRecord(id, tool.name(), params, ToolCallStatus.RUNNING, null));
            // 3.框架可能返回错误响应，统一按执行失败立即终止
            var response = tool.run(task);
            if (!ToolCallResponse.SUCCESS_STATUS.equals(response.getStatus())) {
                throw new IllegalStateException("工具执行失败：" + tool.name());
            }
            status = ToolCallStatus.SUCCESS;
            return response;
        } catch (TimeoutException failure) {
            status = ToolCallStatus.TIMEOUT;
            throw new IllegalStateException("工具调用超过最长等待时间：" + tool.name(), failure);
        } catch (InterruptedException failure) {
            status = ToolCallStatus.CANCELLED;
            Thread.currentThread().interrupt();
            throw new IllegalStateException("工具调用被中断：" + tool.name(), failure);
        } catch (CancellationException failure) {
            status = ToolCallStatus.CANCELLED;
            throw failure;
        } finally {
            active = null;
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            String prefix = "langfuse.observation.metadata.";
            context.addHighCardinalityKeyValue(KeyValue.of(prefix + "status", status.name()));
            context.addHighCardinalityKeyValue(KeyValue.of(prefix + "sequence", Integer.toString(id)));
            context.addHighCardinalityKeyValue(KeyValue.of(prefix + "attempt", Integer.toString(attempt)));
            context.addHighCardinalityKeyValue(KeyValue.of(prefix + "executed", executed.toString()));
            log.info("Agent工具调用 tool={} userId={} attempt={} status={} elapsedMs={} conversationId={} id={} toolCallId={} executed={}",
                    tool.name(), userId, attempt, status, elapsed, conversationId, id, request.getToolCallId(), executed.get());
            events.accept(new ToolCallRecord(id, tool.name(), params, status, elapsed));
        }
    }

    /** 取消当前任务并禁止本轮发起后续业务调用，无参数，无返回值。 */
    public void cancel() {
        cancelled = true;
        var current = active;
        if (current != null) {
            current.cancel(true);
        }
    }
}
