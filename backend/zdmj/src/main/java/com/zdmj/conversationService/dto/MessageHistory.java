package com.zdmj.conversationService.dto;

import com.zdmj.conversationService.enums.MessageRoleEnum;

/**
 * 按会话顺序读取的一条原始问答消息。
 *
 * @param role 消息角色，对应 messages.role 中的用户或助手
 * @param content 消息原文，对应 messages.content，助手回复允许空白
 */
public record MessageHistory(MessageRoleEnum role, String content) {
}
