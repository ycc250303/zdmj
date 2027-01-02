package com.zdmj.agentService.service;

import com.zdmj.agentService.dto.AgentContext;
import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.conversationService.dto.ConversationTurn;
import io.micrometer.observation.Observation;

/** 组装历史消息、系统提示词和本轮工具环境。 */
public interface AgentContextService {

    /**
     * 组装本轮系统提示词、可用工具和模型消息。
     *
     * @param actor 已认证操作者
     * @param request 当前会话和问题
     * @param snapshot 消息事务返回的历史和检索范围
     * @param observation 记录提示词版本的本轮观测
     * @return 本轮执行上下文
     */
    AgentContext prepare(CurrentActor actor, ChatStreamRequest request, ConversationTurn snapshot,
            Observation observation);
}
