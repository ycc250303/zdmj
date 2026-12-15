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
 * 提供当前业务调用的同步和流式模型访问，并在流式调用取消时终止等待响应头的网络请求。
 */
public final class ModelClient implements ChatModel {

    private final ModelHttpClient transport;
    private final OpenAiChatModel chatModel;

    /**
     * 创建当前业务调用专用的模型客户端。
     *
     * @param transport 工厂管理的共享 HTTP 传输客户端
     * @param options 当前调用的地址、凭据、超时和重试等客户端配置
     * @param modelOptions 模型名称及生成参数等模型默认选项
     * @param observationRegistry 应用观测注册表，用于记录模型调用的观测信息
     */
    public ModelClient(HttpClient transport, ClientOptions options, OpenAiChatOptions modelOptions,
            ObservationRegistry observationRegistry) {
        // 1.隔离当前调用的待响应请求，防止取消影响其他用户的模型连接。
        this.transport = new ModelHttpClient(transport);
        ClientOptions scopedOptions = options.toBuilder().httpClient(this.transport).build();
        // 2.同步和流式模型复用本次配置及应用观测注册表。
        this.chatModel = OpenAiChatModel.builder().openAiClient(new OpenAIClientImpl(scopedOptions))
                .openAiClientAsync(new OpenAIClientAsyncImpl(scopedOptions))
                .options(modelOptions).observationRegistry(observationRegistry).build();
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
     * 流式调用模型并返回响应片段，支持下游取消当前调用。
     *
     * @param prompt 本次调用的消息列表及请求级模型选项
     * @return 模型响应片段流，调用失败通过流的错误信号传播
     */
    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        // 1.下游取消时中断等待响应头的请求，响应正文的关闭继续由模型客户端处理。
        return chatModel.stream(prompt).doOnCancel(transport::close);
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
