package com.zdmj.agentService.service;

import com.zdmj.agentService.dto.AgentEvent;
import com.zdmj.agentService.dto.ChatStreamRequest;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.conversationService.dto.ConversationTurn;
import reactor.core.publisher.Flux;

/**
 * 使用当前用户的模型和已授权工具执行一轮 Agent 对话。
 */
public interface AgentService {

    /**
     * 执行一轮对话，按发生顺序返回工具状态和回复正文。
     *
     * @param actor 服务端已认证的操作者
     * @param request 已校验归属的会话编号与当前问题
     * @param snapshot 已提交的助手消息编号、历史和检索范围
     * @return 可取消的事件流，执行异常沿流传递
     */
    Flux<AgentEvent> streamAnswer(CurrentActor actor, ChatStreamRequest request, ConversationTurn snapshot);
}
