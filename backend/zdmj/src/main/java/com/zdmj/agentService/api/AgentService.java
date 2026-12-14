package com.zdmj.agentService.api;

import com.zdmj.common.context.CurrentActor;
import reactor.core.publisher.Flux;

/**
 * 为会话模块提供统一的 Agent 对话入口，按当前用户和本轮输入生成回复。
 */
public interface AgentService {

    /**
     * 执行一轮对话，按生成顺序返回回复正文。
     *
     * @param actor 服务端已认证的操作者
     * @param request 已完成会话归属校验的本轮输入
     * @return 可取消的文本增量流，检索和模型异常沿流传递
     */
    Flux<String> streamAnswer(CurrentActor actor, AgentRequest request);
}