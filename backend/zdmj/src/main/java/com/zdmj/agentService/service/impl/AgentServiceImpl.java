package com.zdmj.agentService.service.impl;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitHook;
import com.zdmj.agentService.dto.AgentEvent;
import com.zdmj.agentService.dto.AgentRequest;
import com.zdmj.agentService.service.AgentService;
import com.zdmj.agentService.enums.ToolCallStatus;
import com.zdmj.agentService.tools.AgentTool;
import com.zdmj.agentService.tools.AgentToolInterceptor;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.service.PromptService;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.template.NoOpTemplateRenderer;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** 使用用户配置的模型执行一轮 ReAct 对话，按会话权限提供工具并输出执行事件。 */
@Service
@RequiredArgsConstructor
public class AgentServiceImpl implements AgentService {

    private static final Duration ROUND_TIMEOUT = Duration.ofSeconds(180);
    private final ModelGateway modelGateway;
    private final PromptService prompts;
    private final List<AgentTool> tools;
    private final ObservationRegistry registry;
    private final AiObservations observations;

    /**
     * 每次订阅独立执行一轮对话，准备阶段和流式执行共用同一截止时间。
     *
     * @param actor   已认证的操作者
     * @param request 本轮问题、历史及已授权的知识范围
     * @return 有序的工具状态和回答增量，取消时停止当前执行
     */
    @Override
    public Flux<AgentEvent> streamAnswer(CurrentActor actor, AgentRequest request) {
        return Flux.deferContextual(context -> {
            var parent = context.<Observation>getOrDefault(
                    ObservationThreadLocalAccessor.KEY, registry.getCurrentObservation());
            var agent = observations.create(registry, "career-agent", "agent", actor, request.message())
                    .parentObservation(parent).start();
            var answer = observations.isCaptureContentEnabled() ? new StringBuilder() : null;
            // 1.总时限覆盖模型准备和全部工具循环，收到增量时不重新计时
            long deadline = System.nanoTime() + ROUND_TIMEOUT.toNanos();
            return Flux.defer(() -> startRound(actor, request, agent))
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(Mono.delay(ROUND_TIMEOUT),
                            event -> Mono.delay(Duration.ofNanos(deadline - System.nanoTime())))
                    .doOnNext(event -> {
                        if (answer != null && event.text() != null) {
                            answer.append(event.text());
                        }
                    })
                    // 2.在限时操作之后记录终态，区分超时错误与下游取消
                    .doOnError(agent::error)
                    .doFinally(signal -> observations.stopStream(agent, status(agent, signal), answer))
                    .contextWrite(current -> current.put(ObservationThreadLocalAccessor.KEY, agent));
        });
    }

    /**
     * 根据用户模型、会话授权范围和历史消息准备一轮 ReAct 执行。
     *
     * @param actor   服务端操作者
     * @param request 本轮会话输入
     * @param observation 本轮 Agent 观测
     * @return 合并后的执行事件流
     */
    private Flux<AgentEvent> startRound(CurrentActor actor, AgentRequest request, Observation observation) {
        // 1.获取用户模型与提示词，关联本轮观测
        var model = modelGateway.getChatModel(actor);
        var prompt = prompts.getAgentSystemPrompt();
        observations.associatePrompt(observation, prompt.name(), prompt.version());
        // 2.每轮只准备一次工具和环境信息，保留原始系统模板供其他会话复用
        var available = new ArrayList<AgentTool>();
        var systemPrompt = new StringBuilder(prompt.system());
        for (var tool : tools) {
            var preparation = tool.prepareContext(actor, request);
            if (preparation.available()) {
                available.add(tool);
            }
            if (!preparation.context().isEmpty()) {
                systemPrompt.append("\n\n").append(preparation.context());
            }
        }
        var progress = Sinks.many().unicast().<AgentEvent>onBackpressureBuffer();
        // 3.创建本轮工具执行控制与状态事件
        var round = new AgentToolInterceptor(actor, request, available,
                record -> {
                    if (record.status() == ToolCallStatus.LIMIT_EXCEEDED || record.status() == ToolCallStatus.TIMEOUT) {
                        observation.getContext().put(ToolCallStatus.class, record.status());
                    }
                    progress.emitNext(new AgentEvent(null, record), Sinks.EmitFailureHandler.FAIL_FAST);
                }, registry, observation);

        // 4.配置由 ReactAgent 驱动的模型与工具循环
        var agent = ReactAgent.builder().name("career_agent").model(model)
                .systemPrompt(systemPrompt.toString())
                .templateRenderer(new NoOpTemplateRenderer())
                .observationRegistry(registry)
                .hooks(ModelCallLimitHook.builder().runLimit(8).exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
                        .build())
                .tools(round.callbacks())
                .toolContext(Map.of("actor", actor, "request", request))
                .interceptors(round)
                .parallelToolExecution(false)
                .toolExecutionExceptionProcessor(new DefaultToolExecutionExceptionProcessor(true))
                .build();

        // 5.按原顺序加载历史，再追加一次当前问题
        List<Message> messages = new ArrayList<>();
        request.history().forEach(item -> messages.add(item.toMessage()));
        messages.add(new UserMessage(request.message()));
        // 6.仅转发模型回答正文和工具事件，取消时终止当前工具
        var replies = Mono.fromCallable(() -> agent.streamMessages(messages)).flatMapMany(events -> events)
                .ofType(AssistantMessage.class)
                .filter(message -> !message.hasToolCalls())
                .mapNotNull(AssistantMessage::getText)
                .filter(text -> !text.isEmpty())
                .map(AgentEvent::delta)
                .doOnComplete(() -> progress.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST));

        return Flux.merge(progress.asFlux(), replies).doOnCancel(round::cancel);
    }

    /**
     * 识别本轮的结束原因，保留工具失败时已记录的限额或超时信息。
     * @param agent 本轮观测
     * @param signal 流结束信号
     * @return Langfuse 业务状态
     */
    private static String status(Observation agent, SignalType signal) {
        if (signal == SignalType.CANCEL) {
            return "CANCELLED";
        }
        if (signal == SignalType.ON_COMPLETE) {
            return "COMPLETED";
        }
        var context = agent.getContext();
        if (context.getError() instanceof TimeoutException) {
            return "TIMEOUT";
        }
        if (context.getError() instanceof ModelCallLimitExceededException) {
            return "LIMIT_EXCEEDED";
        }
        return context.getOrDefault(ToolCallStatus.class, ToolCallStatus.FAILED).name();
    }
}
