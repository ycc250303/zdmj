package com.zdmj.common.config;

import com.openai.core.ClientOptions;
import com.openai.core.Timeout;
import com.openai.core.http.HttpClient;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Optional;
import okhttp3.Interceptor;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * 管理对话、连通性探测和嵌入模型共享的网络资源，为每次调用单独设置地址、凭据和超时。
 */
@Component
public class OpenAiClientResources {

    private final HttpClient transport;
    private final ClientOptions sharedClientOptions;

    /**
     * 创建当前应用上下文使用的模型连接资源和配置模板。
     *
     * @param observationRegistry 应用网络请求的观测注册表
     * @param streamingInterceptor 对话模块提供的流式取消拦截器，独立知识导入应用无需注册
     */
    public OpenAiClientResources(ObservationRegistry observationRegistry,
            @Qualifier("openAiStreamingInterceptor") Optional<Interceptor> streamingInterceptor) {
        // 1.保留原始传输客户端，便于对话模块直接取消等待响应头的网络请求。
        var builder = SpringAiOpenAiHttpClient.builder().observationRegistry(observationRegistry);
        streamingInterceptor.ifPresent(builder::interceptor);
        this.transport = builder.build();
        // 2.模板仅持有共享资源，调用凭据由具体模型提供。
        this.sharedClientOptions = ClientOptions.builder().httpClient(transport).apiKey("").maxRetries(0).build();
    }

    /**
     * 获取用于按请求管理取消操作的底层传输客户端，无参数。
     *
     * @return 未经 SDK 重试和认证逻辑包装的共享客户端，由当前资源管理类统一关闭
     */
    public HttpClient transport() {
        return transport;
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
    public ClientOptions clientOptions(String baseUrl, String apiKey, int connectTimeoutMs, int readTimeoutMs) {
        // 1.设置连接和空闲读取超时，写入和整个请求不设置超时上限。
        Timeout timeout = Timeout.builder().connect(Duration.ofMillis(connectTimeoutMs))
                .read(Duration.ofMillis(readTimeoutMs)).write(Duration.ZERO).request(Duration.ZERO).build();
        // 2.基于共享配置写入本次调用的版本路径、密钥和请求标识，并关闭自动重试。
        return sharedClientOptions.toBuilder().baseUrl(baseUrl + "/v1").apiKey(apiKey)
                .timeout(timeout).maxRetries(0).putHeader("User-Agent", "spring-ai").build();
    }

    /**
     * 在应用停止时释放共享网络与执行资源，无参数，无返回值。
     */
    @PreDestroy
    public void close() {
        sharedClientOptions.close();
    }
}
