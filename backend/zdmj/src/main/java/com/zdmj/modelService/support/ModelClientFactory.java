package com.zdmj.modelService.support;

import com.openai.core.ClientOptions;
import com.zdmj.common.config.OpenAiClientResources;
import com.zdmj.modelService.enums.ModelCode;

import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import okhttp3.Interceptor;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Okio;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

/**
 * 创建用户对话和连通性探测使用的模型，并提供流式响应取消处理。
 */
@Component
public class ModelClientFactory {

    /** 业务对话连接超时，单位为毫秒。 */
    private static final int CHAT_CONNECT_TIMEOUT_MS = 10_000;
    /** 业务对话读取超时，单位为毫秒。 */
    private static final int CHAT_READ_TIMEOUT_MS = 300_000;
    /** 连通性探测连接超时，单位为毫秒。 */
    private static final int PROBE_CONNECT_TIMEOUT_MS = 5_000;
    /** 连通性探测读取超时，单位为毫秒。 */
    private static final int PROBE_READ_TIMEOUT_MS = 30_000;

    private final ObservationRegistry observationRegistry;
    private final OpenAiClientResources resources;

    /**
     * 创建使用共享连接资源的对话模型工厂。
     *
     * @param observationRegistry 记录对话模型调用的观测注册表
     * @param resources 应用共享的模型连接资源
     */
    public ModelClientFactory(ObservationRegistry observationRegistry, OpenAiClientResources resources) {
        this.observationRegistry = observationRegistry;
        this.resources = resources;
    }

    /**
     * 为应用的模型客户端提供流式响应取消处理，无参数。
     *
     * @return 在关闭流式响应时取消当前网络请求的拦截器
     */
    @Bean
    public static Interceptor openAiStreamingInterceptor() {
        return ModelClientFactory::cancelStreamingCallOnClose;
    }

    /**
     * 创建当前用户本次业务调用使用的对话模型。
     *
     * @param model 已解析的模型目录项，包含服务地址、模型名称及供应商参数
     * @param apiKey 已由调用方校验并解密的用户模型密钥
     * @return 支持同步调用和可取消流式调用的业务模型
     */
    public ChatModel buildUserModel(ModelCode model, String apiKey) {
        return buildChatModel(model, apiKey, false);
    }

    /**
     * 创建用于验证模型配置能否正常调用的探测模型。
     *
     * @param model 待验证的模型目录项
     * @param apiKey 待验证的模型密钥
     * @return 使用探测专属超时和生成参数的对话模型
     */
    public ChatModel buildProbe(ModelCode model, String apiKey) {
        return buildChatModel(model, apiKey, true);
    }

    /**
     * 根据模型目录项和密钥创建指定用途的对话模型。
     *
     * @param model 对话模型的目录项
     * @param apiKey 本次调用使用的模型密钥
     * @param connectivityProbe 是否用于连通性探测，true 表示探测，false 表示业务调用
     * @return 使用对应调用配置的对话模型
     */
    private ChatModel buildChatModel(ModelCode model, String apiKey, boolean connectivityProbe) {
        // 1.按业务或探测入口选择连接和读取超时，禁止 SDK 自动重试。
        int connectTimeout = connectivityProbe ? PROBE_CONNECT_TIMEOUT_MS : CHAT_CONNECT_TIMEOUT_MS;
        int readTimeout = connectivityProbe ? PROBE_READ_TIMEOUT_MS : CHAT_READ_TIMEOUT_MS;
        ClientOptions clientOptions = resources.clientOptions(model.baseUrl(), apiKey, connectTimeout, readTimeout);
        // 2.业务调用和连通性探测共用客户端装配，分别使用对应的模型选项。
        return new ModelClient(resources.transport(), clientOptions, chatOptions(model, connectivityProbe),
                observationRegistry);
    }

    /**
     * 生成指定模型及调用用途对应的默认对话选项。
     *
     * @param model 提供模型名称及供应商扩展参数的目录项
     * @param connectivityProbe 是否用于连通性探测，true 表示探测，false 表示业务调用
     * @return 业务调用或连通性探测使用的模型选项
     */
    private OpenAiChatOptions chatOptions(ModelCode model, boolean connectivityProbe) {
        // 1.设置模型名称、零次自动重试及供应商的关闭思考参数。
        OpenAiChatOptions.Builder builder = OpenAiChatOptions.builder()
                .model(model.apiModelName()).maxRetries(0).extraBody(model.thinkingDisabledExtraBody());
        // 2.将探测输出限制为一个 token，并将采样温度设置为零。
        if (connectivityProbe) {
            builder.maxTokens(1).temperature(0.0);
        }
        return builder.build();
    }

    /**
     * 获取 HTTP 响应，并为流式响应装配支持安全取消的正文输入源。
     *
     * @param chain 当前 HTTP 请求的拦截器调用链，提供请求及其网络调用对象
     * @return 流式响应返回已适配的响应，其他响应保持原样返回
     * @throws IOException HTTP 请求执行失败时抛出
     */
    private static Response cancelStreamingCallOnClose(Interceptor.Chain chain) throws IOException {
        // 1.执行请求并读取响应类型，仅对服务端事件流的正文进行适配。
        Response response = chain.proceed(chain.request());
        ResponseBody body = response.body();
        if (body.contentType() == null || !"text".equals(body.contentType().type())
                || !"event-stream".equals(body.contentType().subtype())) {
            return response;
        }
        // 2.包装正文输入源，使关闭正文时先取消网络调用，再等待读取结束后释放输入源。
        return response.newBuilder().body(ResponseBody.create(body.contentType(), body.contentLength(),
                Okio.buffer(new ModelResponseSource(body.source(), chain.call())))).build();
    }
}
