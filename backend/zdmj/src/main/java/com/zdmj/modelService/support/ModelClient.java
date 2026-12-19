package com.zdmj.modelService.support;

import com.openai.client.OpenAIClientAsyncImpl;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.core.http.HttpClient;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Flux;

/**
 * 提供当前业务调用的模型访问，按流式订阅隔离取消状态并终止等待响应头的网络请求。
 */
public final class ModelClient implements ChatModel {

    private final HttpClient transport;
    private final ClientOptions clientOptions;
    private final OpenAiChatOptions modelOptions;
    private final ObservationRegistry observationRegistry;
    private final OpenAiChatModel chatModel;

    /**
     * 创建复用共享传输资源、支持同步和流式访问的业务模型客户端。
     *
     * @param transport 工厂管理的共享 HTTP 传输客户端
     * @param options 当前调用的地址、凭据、超时和重试等客户端配置
     * @param modelOptions 模型名称及生成参数等模型默认选项
     * @param observationRegistry 应用观测注册表，用于记录模型调用的观测信息
     */
    public ModelClient(HttpClient transport, ClientOptions options, OpenAiChatOptions modelOptions,
            ObservationRegistry observationRegistry) {
        // 1.保存本轮配置并复用共享网络资源，流式调用独立管理取消状态。
        this.transport = transport;
        this.clientOptions = options;
        this.modelOptions = modelOptions;
        this.observationRegistry = observationRegistry;
        this.chatModel = createChatModel(transport);
    }

    /**
     * 同步调用模型并取得生成结果，调用异常直接向调用方传播。
     *
     * @param prompt 本次调用的消息列表及请求级模型选项
     * @return 模型生成的响应，包含生成结果及响应元数据
     */
    @Override
    public ChatResponse call(Prompt prompt) {
        return chatModel.call(prompt);
    }

    /**
     * 流式调用模型并返回响应片段，取消当前订阅后仍允许同一 Agent 发起后续模型调用。
     *
     * @param prompt 本次调用的消息列表及请求级模型选项
     * @return 模型响应片段流，调用失败通过流的错误信号传播
     */
    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.defer(() -> {
            // 1.每次订阅隔离取消状态，避免框架结束单次模型流时影响后续工具循环。
            var streamTransport = new ModelHttpClient(transport);
            return createChatModel(streamTransport).stream(prompt).doOnCancel(streamTransport::close);
        });
    }

    /**
     * 根据本轮固定配置创建模型，绑定当前调用使用的传输资源。
     *
     * @param currentTransport 同步调用的共享传输或流式订阅独立的取消管理器
     * @return 使用本轮地址、凭据、模型选项和观测注册表的对话模型
     */
    private OpenAiChatModel createChatModel(HttpClient currentTransport) {
        ClientOptions scopedOptions = clientOptions.toBuilder().httpClient(currentTransport).build();
        return OpenAiChatModel.builder().openAiClient(new OpenAIClientImpl(scopedOptions))
                .openAiClientAsync(new OpenAIClientAsyncImpl(scopedOptions))
                .options(modelOptions).observationRegistry(observationRegistry).build();
    }

    /**
     * 获取模型默认选项，供 Spring AI 合并请求级参数。
     *
     * @return 当前模型的默认调用选项
     */
    @Override
    public ChatOptions getOptions() {
        return chatModel.getOptions();
    }

}
