package com.zdmj.conversationService.dto;

import java.util.List;

/**
 * 保存本轮助手消息编号和创建问答时锁定的会话数据。
 *
 * @param assistantMessageId 本轮助手占位消息编号，对应 messages.id
 * @param history 写入当前问题前的历史问答，按消息序号升序排列
 * @param config 本轮会话检索范围
 */
public record ConversationTurn(Long assistantMessageId, List<MessageHistory> history,
        ConversationConfig config) {

    /**
     * 构造不可变的会话快照。
     *
     * @param assistantMessageId 助手消息编号
     * @param history 历史问答
     * @param config 会话配置
     */
    public ConversationTurn {
        history = List.copyOf(history);
    }
}
