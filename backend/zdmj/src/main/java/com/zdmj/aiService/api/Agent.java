package com.zdmj.aiService.api;

import reactor.core.publisher.Flux;

/**
 * 项目级 Agent 执行契约，提供绑定已检查身份的当前操作者的流式对话能力。
 */
public interface Agent {

    /**
     * 流式对话入口
     *
     * <p>沿用创建时绑定的身份，调用时完成请求校验与模型配置读取，订阅后启动模型生成。
     * 取消订阅会向上游模型调用传播。
     *
     * @param request 当前问题、提示词变量、历史消息及历史完成情况
     * @return 模型增量文本流，执行异常通过流传播
     */
    Flux<String> stream(ModelRequest request);
}
