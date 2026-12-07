package com.zdmj.aiService.service;

import com.zdmj.aiService.api.Agent;
import com.zdmj.aiService.api.ModelRequest;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import java.util.function.Function;
import org.springframework.ai.chat.client.ChatClient.ChatClientRequestSpec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

/**
 * 使用创建入口已检查并绑定的操作者执行流式对话，负责生成观测及错误、取消信号的传播。
 */
public final class AgentExecutor implements Agent {
    private final CurrentActor actor;
    private final Function<ModelRequest, ChatClientRequestSpec> requestFactory;
    private final ObservationRegistry observationRegistry;
    private final AiObservations aiObservations;

    /**
     * 创建绑定操作者和执行依赖的 Agent。
     *
     * 构造结果：可执行流式对话的 Agent，不在构造期间读取模型配置或发起请求。
     *
     * @param actor               创建入口已检查的当前操作者
     * @param requestFactory      负责请求校验、模型配置读取及消息装配的函数
     * @param observationRegistry 应用统一观测注册器
     * @param aiObservations      AI 观测内容及公共属性处理组件
     */
    public AgentExecutor(
            CurrentActor actor,
            Function<ModelRequest, ChatClientRequestSpec> requestFactory,
            ObservationRegistry observationRegistry,
            AiObservations aiObservations) {
        this.actor = actor;
        this.requestFactory = requestFactory;
        this.observationRegistry = observationRegistry;
        this.aiObservations = aiObservations;
    }

    /**
     * 流式对话入口
     *
     * 调用时完成请求校验与模型配置读取，订阅后启动模型生成。
     * 取消订阅会向上游模型调用传播。
     *
     * @param request 当前问题、提示词变量、历史消息及历史完成情况
     * @return 模型增量文本流，执行异常通过流传播
     */
    @Override
    public Flux<String> stream(ModelRequest request) {
        // 1.构建请求
        ChatClientRequestSpec spec = requestFactory.apply(request).user(request.message());

        return Flux.deferContextual(context -> {
            // 2.关联当前会话观测，建立本次订阅的生成观测。
            Observation parent = context.getOrDefault(
                    ObservationThreadLocalAccessor.KEY,
                    observationRegistry.getCurrentObservation());

            // 3.创建观测
            Observation observation = aiObservations.create(
                    observationRegistry,
                    "generate-stream",
                    "chain",
                    actor,
                    request.message())
                    .parentObservation(parent)
                    .start();

            // 4.订阅后调用模型，独立累计本次实际发出的回复。
            StringBuilder output = new StringBuilder();

            return Flux.defer(() -> spec.stream().content())
                    .doOnNext(output::append)
                    .doOnError(observation::error)
                    .doFinally(signal -> {
                        try {
                            // 4.记录结束状态，保留完成回复或实际生成的部分内容。
                            observation.highCardinalityKeyValue(
                                    "langfuse.observation.metadata.status",
                                    signal.name());

                            // 5.记录输出结果
                            if (signal == SignalType.ON_COMPLETE || !output.isEmpty()) {
                                aiObservations.output(observation.getContext(), output.toString());
                            }
                        } finally {
                            observation.stop();
                        }
                    })
                    .contextWrite(current -> current.put(ObservationThreadLocalAccessor.KEY, observation));
        });
    }
}
