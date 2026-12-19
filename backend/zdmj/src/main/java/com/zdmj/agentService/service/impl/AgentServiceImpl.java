package com.zdmj.agentService.service.impl;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitHook;
import com.zdmj.agentService.api.AgentEvent;
import com.zdmj.agentService.api.AgentRequest;
import com.zdmj.agentService.api.AgentService;
import com.zdmj.agentService.tools.AgentTool;
import com.zdmj.agentService.tools.AgentToolInterceptor;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.modelService.api.ModelGateway;
import com.zdmj.modelService.api.PromptService;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.template.NoOpTemplateRenderer;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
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
            long deadline = System.nanoTime() + ROUND_TIMEOUT.toNanos();
            var parent = context.<Observation>getOrDefault(
                    ObservationThreadLocalAccessor.KEY, registry.getCurrentObservation());
            return Mono.fromCallable(() -> startRound(actor, request, parent))
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMapMany(events -> events)
                    // 1.所有事件共用同一截止时间，超时后取消模型订阅
                    .timeout(Mono.delay(ROUND_TIMEOUT),
                            event -> Mono.delay(Duration.ofNanos(deadline - System.nanoTime())));
        });
    }

    /**
     * 根据用户模型、会话授权范围和历史消息准备一轮 ReAct 执行。
     *
     * @param actor   服务端操作者
     * @param request 本轮会话输入
     * @param parent  本轮会话观测，非会话独立调用时可以为空
     * @return 合并后的执行事件流
     */
    private Flux<AgentEvent> startRound(CurrentActor actor, AgentRequest request, Observation parent) {
        // 1.获取用户模型与提示词，关联本轮观测
        var model = modelGateway.getChatModel(actor);
        var prompt = prompts.getAgentSystemPrompt();
        var generation = observations.create(registry, "generate-stream", "agent", actor, request.message())
                .parentObservation(parent);
        observations.associatePrompt(generation, prompt.name(), prompt.version());
        // 2.检查工具是否适用于本次对话
        var available = tools.stream().filter(tool -> tool.isAvailable(request)).toList();
        var progress = Sinks.many().unicast().<AgentEvent>onBackpressureBuffer();
        // 3.创建本轮工具执行控制与状态事件
        var round = new AgentToolInterceptor(
                actor,
                request,
                available,
                record -> progress.emitNext(new AgentEvent(null, record), Sinks.EmitFailureHandler.FAIL_FAST),
                registry,
                generation);

        // 4.配置由 ReactAgent 驱动的模型与工具循环
        var agent = ReactAgent.builder().name("career_agent").model(model)
                .systemPrompt(prompt.system())
                .templateRenderer(new NoOpTemplateRenderer())
                .observationRegistry(registry)
                .hooks(ModelCallLimitHook.builder().runLimit(8).exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
                        .build())
                .tools(round.callbacks())
                .toolContext(Map.of("actor", actor, "request", request))
                .interceptors(round)
                .toolCallLimits(-1, -1)
                .parallelToolExecution(false)
                .toolExecutionExceptionProcessor(new DefaultToolExecutionExceptionProcessor(true))
                .build();

        // 5.添加消息到会话历史列表
        List<Message> messages = new ArrayList<>();
        for (var item : request.history()) {
            messages.add(switch (item.role()) {
                case USER -> new UserMessage(item.content());
                case ASSISTANT -> new AssistantMessage(item.content());
            });
        }
        messages.add(new UserMessage(request.message()));
        // 6.延迟启动框架流，只累计回答正文
        var answer = observations.isCaptureContentEnabled() ? new StringBuilder() : null;
        var replies = Mono.fromCallable(() -> agent.streamMessages(messages)).flatMapMany(events -> events)
                .ofType(AssistantMessage.class)
                .filter(message -> !message.hasToolCalls() && message.getText() != null && !message.getText().isEmpty())
                .map(message -> AgentEvent.delta(message.getText()))
                .doOnNext(event -> {
                    if (answer != null) {
                        answer.append(event.text());
                    }
                })
                .doOnComplete(() -> progress.emitComplete(Sinks.EmitFailureHandler.FAIL_FAST));

        // 7.在注入本轮观测上下文前启动观测，合并工具状态与回答并统一结束清理
        return Flux.defer(() -> {
            generation.start();
            return Flux.merge(progress.asFlux(), replies)
                    .doOnCancel(round::cancel)
                    .doOnError(generation::error)
                    .doFinally(signal -> {
                        try {
                            generation.highCardinalityKeyValue("langfuse.observation.metadata.status", signal.name());
                            if (answer != null) {
                                observations.output(generation.getContext(), answer.toString());
                            }
                        } finally {
                            generation.stop();
                        }
                    })
                    .contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, generation));
        });
    }
}
