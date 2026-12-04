package com.zdmj.aiService.support;

import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.core.Timeout;
import com.zdmj.aiService.enums.ModelCode;
import java.io.IOException;
import okhttp3.Interceptor;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Okio;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.stereotype.Component;

/**
 * 统一创建业务对话、连通性探测和平台嵌入模型，并管理这些模型共用的网络与执行资源。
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
    /** 平台嵌入读取超时，单位为毫秒。 */
    private static final int EMBEDDING_READ_TIMEOUT_MS = 120_000;

    private final ObservationRegistry observationRegistry;
    private final SpringAiOpenAiHttpClient httpClient;
    private final ClientOptions sharedClientOptions;

    /**
     * 创建模型客户端工厂，初始化模型调用共用的资源。
     *
     * @param observationRegistry 应用观测注册表，用于记录模型及网络请求的观测信息
     */
    public ModelClientFactory(ObservationRegistry observationRegistry) {
        // 1.创建接入应用观测和流式响应关闭处理的共享 HTTP 客户端。
        this.observationRegistry = observationRegistry;
        this.httpClient = SpringAiOpenAiHttpClient.builder().observationRegistry(observationRegistry)
                .interceptor(this::cancelStreamingCallOnClose).build();
        // 2.创建管理共享资源生命周期的配置模板，实际调用时使用已校验的密钥覆盖空值。
        this.sharedClientOptions = ClientOptions.builder().httpClient(httpClient).apiKey("").maxRetries(0).build();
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
     * 创建用于将文本转换为向量的平台嵌入模型。
     *
     * @param baseUrl 平台模型服务的根地址，不包含末尾斜线和版本路径
     * @param apiKey 已校验的平台模型密钥
     * @param options 嵌入模型名称、向量维度等默认选项
     * @return 使用平台凭据和嵌入专属连接配置的模型
     */
    public OpenAiEmbeddingModel buildEmbeddingModel(String baseUrl, String apiKey, OpenAiEmbeddingOptions options) {
        // 1.使用平台连接配置创建同步客户端，并装配嵌入选项和应用观测注册表。
        return OpenAiEmbeddingModel.builder()
                .openAiClient(new OpenAIClientImpl(clientOptions(baseUrl, apiKey,
                        CHAT_CONNECT_TIMEOUT_MS, EMBEDDING_READ_TIMEOUT_MS)))
                .options(options).observationRegistry(observationRegistry).build();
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
        ClientOptions clientOptions = clientOptions(model.baseUrl(), apiKey, connectTimeout, readTimeout);
        // 2.业务调用和连通性探测共用客户端装配，分别使用对应的模型选项。
        return new ModelClient(httpClient, clientOptions, chatOptions(model, connectivityProbe), observationRegistry);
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
     * 生成当前模型调用的客户端连接与认证配置。
     *
     * @param baseUrl 模型服务的根地址，不包含末尾斜线和版本路径
     * @param apiKey 当前调用使用的模型密钥
     * @param connectTimeoutMs 建立连接的超时时间，单位为毫秒
     * @param readTimeoutMs 等待网络读取的超时时间，单位为毫秒
     * @return 复用共享资源并包含当前地址、密钥及超时设置的客户端配置
     */
    private ClientOptions clientOptions(String baseUrl, String apiKey, int connectTimeoutMs, int readTimeoutMs) {
        // 1.设置连接和空闲读取超时，写入和整个请求不设置超时上限。
        Timeout timeout = Timeout.builder().connect(Duration.ofMillis(connectTimeoutMs))
                .read(Duration.ofMillis(readTimeoutMs)).write(Duration.ZERO).request(Duration.ZERO).build();
        // 2.基于共享配置写入本次调用的版本路径、密钥和请求标识，并关闭自动重试。
        return sharedClientOptions.toBuilder().baseUrl(baseUrl + "/v1").apiKey(apiKey)
                .timeout(timeout).maxRetries(0).putHeader("User-Agent", "spring-ai").build();
    }

    /**
     * 获取 HTTP 响应，并为流式响应装配支持安全取消的正文输入源。
     *
     * @param chain 当前 HTTP 请求的拦截器调用链，提供请求及其网络调用对象
     * @return 流式响应返回已适配的响应，其他响应保持原样返回
     * @throws IOException HTTP 请求执行失败时抛出
     */
    private Response cancelStreamingCallOnClose(Interceptor.Chain chain) throws IOException {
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

    /**
     * 在应用停止时释放工厂管理的共享网络与执行资源。
     *
     * <p>输入参数：无。返回值：无。
     */
    @PreDestroy
    public void close() {
        sharedClientOptions.close();
    }
}
