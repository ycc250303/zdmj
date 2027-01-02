package com.zdmj.conversationService.dto;

import java.time.LocalDateTime;

/**
 * 会话及当前检索范围
 *
 * @param id 会话编号，对应 conversations.id
 * @param userId 所属用户编号
 * @param title 会话标题
 * @param config 会话检索配置
 * @param configVersion 配置版本，对应 conversations.config_version，更新时原样提交
 * @param messageCount 消息数量
 * @param lastMessageAt 最后消息时间
 */
public record ConversationResponse(
        Long id,
        Long userId,
        String title,
        ConversationConfig config,
        long configVersion,
        Integer messageCount,
        LocalDateTime lastMessageAt) {
}
