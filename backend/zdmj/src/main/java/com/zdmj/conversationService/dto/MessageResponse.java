package com.zdmj.conversationService.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 返回会话历史消息及其工具调用记录。
 *
 * @param id 消息编号，对应 messages.id
 * @param conversationId 所属会话编号，对应 messages.conversation_id
 * @param userId 所属用户编号，对应 messages.user_id
 * @param role 消息角色，对应 messages.role，1 用户、2 助手、3 系统
 * @param content 消息正文，对应 messages.content
 * @param toolCalls 按调用顺序排列的工具记录，对应 messages.tool_calls，无记录时为空列表
 * @param sequence 会话内消息顺序，对应 messages.sequence
 * @param createdAt 消息创建时间，对应 messages.created_at
 */
public record MessageResponse(Long id, Long conversationId, Long userId, Integer role, String content,
        List<ToolCallRecord> toolCalls, Integer sequence, LocalDateTime createdAt) {

    /**
     * 构造工具调用列表不可修改的历史消息响应。
     *
     * @param id 消息编号
     * @param conversationId 会话编号
     * @param userId 用户编号
     * @param role 角色码
     * @param content 消息正文
     * @param toolCalls 工具记录
     * @param sequence 会话内顺序
     * @param createdAt 创建时间
     */
    public MessageResponse {
        toolCalls = List.copyOf(toolCalls);
    }
}
