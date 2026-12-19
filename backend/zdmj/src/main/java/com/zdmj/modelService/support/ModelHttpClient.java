package com.zdmj.modelService.support;

import com.openai.core.RequestOptions;
import com.openai.core.http.HttpClient;
import com.openai.core.http.HttpRequest;
import com.openai.core.http.HttpResponse;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 执行当前模型调用的 HTTP 请求，并管理等待响应头的异步请求，支持按调用取消请求。
 */
public final class ModelHttpClient implements HttpClient {

    private final HttpClient transport;
    private final Set<CompletableFuture<HttpResponse>> pendingRequests = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean cancelled = new AtomicBoolean();

    /**
     * 创建当前模型调用专用的 HTTP 请求管理器。
     *
     * @param transport 工厂管理的共享 HTTP 传输客户端
     */
    public ModelHttpClient(HttpClient transport) {
        this.transport = transport;
    }

    /**
     * 执行同步 HTTP 请求并返回响应，调用异常直接向调用方传播。
     *
     * @param request 包含地址、请求方法、请求头和请求体的 HTTP 请求
     * @param requestOptions 本次请求的控制选项，例如请求级超时配置
     * @return HTTP 响应，包含状态、响应头及响应正文访问入口
     */
    @Override
    public HttpResponse execute(HttpRequest request, RequestOptions requestOptions) {
        return transport.execute(request, requestOptions);
    }

    /**
     * 执行异步 HTTP 请求，并将当前调用的取消状态传递给请求。
     *
     * @param request 包含地址、请求方法、请求头和请求体的 HTTP 请求
     * @param requestOptions 本次请求的控制选项，例如请求级超时配置
     * @return HTTP 响应的异步结果，失败时异常完成，取消时进入取消状态
     */
    @Override
    public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions requestOptions) {
        // 1.登记底层传输的原始异步结果，使取消能够传递到实际 HTTP 请求。
        CompletableFuture<HttpResponse> future = transport.executeAsync(request, requestOptions);
        pendingRequests.add(future);
        future.whenComplete((response, error) -> pendingRequests.remove(future));
        // 2.复核登记前是否已取消，覆盖取消与请求初始化并发发生的情况。
        if (cancelled.get()) {
            future.cancel(true);
        }
        return future;
    }

    /**
     * 取消当前调用中等待响应头的异步请求，并保留已取消状态。
     */
    @Override
    public void close() {
        // 1.标记当前调用已取消，并取消已登记的请求；共享资源由工厂统一释放。
        cancelled.set(true);
        pendingRequests.forEach(future -> future.cancel(true));
    }
}
