package com.zdmj.modelService.support;

import java.io.IOException;
import okhttp3.Call;
import okio.Buffer;
import okio.ForwardingSource;
import okio.Source;

/**
 * 管理流式模型响应正文的读取与关闭，支持取消当前网络请求并保证读取和关闭按顺序执行。
 */
public final class ModelResponseSource extends ForwardingSource {

    private final Call call;

    /**
     * 创建当前流式响应正文的输入源适配器。
     *
     * @param source 当前响应正文的原始字节输入源
     * @param call 当前响应对应的 OkHttp 网络请求，用于取消当前调用
     */
    public ModelResponseSource(Source source, Call call) {
        super(source);
        this.call = call;
    }

    /**
     * 从响应正文读取字节并写入目标缓冲区。
     *
     * @param sink 接收本次读取内容的目标缓冲区
     * @param byteCount 本次最多读取的字节数，必须为非负数
     * @return 实际读取的字节数，到达输入末尾时返回 -1
     * @throws IOException 网络或输入源读取失败时抛出
     */
    @Override
    public synchronized long read(Buffer sink, long byteCount) throws IOException {
        // 1.持有与关闭操作共用的同步锁执行读取，防止底层超时状态被并发修改。
        return super.read(sink, byteCount);
    }

    /**
     * 终止当前网络请求并释放响应正文的输入源。
     *
     * @throws IOException 输入源关闭失败时抛出
     */
    @Override
    public void close() throws IOException {
        // 1.先中断当前调用，保证持有读取锁的线程能够及时退出。
        call.cancel();
        // 2.读取退出后关闭输入源，保持底层超时进入与退出操作成对完成。
        synchronized (this) {
            super.close();
        }
    }
}
