package com.zdmj.conversationService.dto;

import com.zdmj.agentService.api.ToolCallRecord;
import com.zdmj.conversationService.enums.MessageRoleEnum;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 返回会话历史中的消息正文及按调用顺序排列的工具记录。
 *
 * @param id 消息编号，对应 messages.id
 * @param conversationId 会话编号
 * @param userId 所属用户编号
 * @param role 消息角色，对应 messages.role：1 用户、2 助手、3 系统
 * @param content 消息正文
 * @param toolCalls 工具调用快照，无记录时为空列表
 * @param sequence 会话内消息顺序
 * @param createdAt 创建时间
 */
public record MessageResponse(
        Long id,
        Long conversationId,
        Long userId,
        Integer role,
        String content,
        List<ToolCallRecord> toolCalls,
        Integer sequence,
        LocalDateTime createdAt) {

    /** 构造消息响应并保留独立的工具记录列表。 */
    public MessageResponse {
        toolCalls = List.copyOf(toolCalls);
    }

    /**
     * 获取消息角色。
     * @return 角色枚举
     */
    public MessageRoleEnum getRoleEnum() {
        return MessageRoleEnum.fromCode(this.role);
    }
}
