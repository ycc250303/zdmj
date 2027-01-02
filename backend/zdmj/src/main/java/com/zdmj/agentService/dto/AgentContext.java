package com.zdmj.agentService.dto;

import com.zdmj.agentService.tools.AgentTool;
import java.util.List;
import org.springframework.ai.chat.messages.Message;

/**
 * 一轮模型和工具循环共用的输入。
 *
 * @param systemPrompt 追加本轮环境信息的系统提示词
 * @param tools 已通过本轮可用性检查的工具
 * @param messages 历史消息和最后一条当前问题，按提交给模型的顺序排列
 */
public record AgentContext(String systemPrompt, List<AgentTool> tools, List<Message> messages) {

    /**
     * 构造本轮上下文，固定工具与消息的顺序。
     *
     * @param systemPrompt 本轮系统提示词
     * @param tools 可用工具
     * @param messages 已组装的模型输入
     */
    public AgentContext {
        tools = List.copyOf(tools);
        messages = List.copyOf(messages);
    }
}
