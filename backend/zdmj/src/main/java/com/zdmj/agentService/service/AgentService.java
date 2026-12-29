package com.zdmj.agentService.service;

import com.zdmj.agentService.dto.AgentEvent;
import com.zdmj.agentService.dto.AgentRequest;

import com.zdmj.common.context.CurrentActor;
import reactor.core.publisher.Flux;

/**
 * 为会话模块提供统一的 Agent 对话入口，按当前用户和本轮输入生成回复。
 */
public interface AgentService {

    /**
     * 执行一轮对话，按发生顺序返回工具状态和回复正文。
     *
     * @param actor 服务端已认证的操作者
     * @param request 已完成会话归属校验的本轮输入
     * @return 可取消的事件流，执行异常沿流传递
     */
    Flux<AgentEvent> streamAnswer(CurrentActor actor, AgentRequest request);
}
