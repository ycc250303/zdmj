package com.zdmj.agentService.service.impl;

import com.zdmj.agentService.dto.AgentContext;
import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.agentService.service.AgentContextService;
import com.zdmj.agentService.tools.AgentTool;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.modelService.service.PromptService;
import io.micrometer.observation.Observation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.stereotype.Service;

/** 根据会话历史和当前用户的工具权限组装本轮模型上下文。 */
@Service
@RequiredArgsConstructor
public class AgentContextServiceImpl implements AgentContextService {

    private static final int HISTORY_TURNS = 20;
    private final PromptService prompts;
    private final List<AgentTool> tools;
    private final AiObservations observations;

    /**
     * 获取本轮提问前应读取的历史问答轮数上限，无参数。
     *
     * @return 按用户问题计数的历史轮数上限
     */
    @Override
    public int historyTurnLimit() {
        return HISTORY_TURNS;
    }

    /**
     * 组装本轮系统提示词、可用工具和模型消息。
     *
     * @param actor 已认证操作者
     * @param request 当前会话和问题
     * @param snapshot 消息事务返回的历史和检索范围
     * @param observation 记录提示词版本的本轮观测
     * @return 本轮执行上下文
     */
    @Override
    public AgentContext prepare(CurrentActor actor, ChatStreamRequest request, ConversationTurn snapshot,
            Observation observation) {
        // 1.按原顺序保留历史问题和非空回复，包括失败或取消前收到的正文
        List<Message> messages = new ArrayList<>(snapshot.history().size() + 1);
        for (var item : snapshot.history()) {
            switch (item.role()) {
                case USER -> {
                    if (item.content() == null || item.content().isBlank()) {
                        throw new IllegalArgumentException("历史消息内容不能为空白");
                    }
                    messages.add(new UserMessage(item.content()));
                }
                case ASSISTANT -> {
                    if (!item.content().isBlank()) {
                        messages.add(new AssistantMessage(item.content()));
                    }
                }
                case SYSTEM -> throw new IllegalStateException("历史问答中包含系统消息");
            }
        }
        messages.add(new UserMessage(request.message()));

        // 2.关联本轮系统提示词版本
        var prompt = prompts.getAgentSystemPrompt();
        observations.associatePrompt(observation, prompt.name(), prompt.version());
        // 3.按会话检索范围准备工具及环境信息
        var available = new ArrayList<AgentTool>();
        var systemPrompt = new StringBuilder(prompt.system());
        for (var tool : tools) {
            var preparation = tool.prepareContext(actor, snapshot.config());
            if (preparation.available()) {
                available.add(tool);
            }
            if (!preparation.context().isEmpty()) {
                systemPrompt.append("\n\n").append(preparation.context());
            }
        }
        // 4.为工具回调绑定本轮身份、会话和检索范围
        var toolContext = new ToolContext(Map.of(
                "actor", actor, "conversationId", request.conversationId(), "config", snapshot.config()));
        return new AgentContext(systemPrompt.toString(), available, toolContext, messages);
    }
}
