package com.zdmj.conversationService.dto;

/**
 * 会话删除通知，供 Agent 在事务提交后取消该会话的生成任务。
 *
 * @param conversationId 已删除会话编号
 */
public record ConversationDeletedEvent(Long conversationId) { }
