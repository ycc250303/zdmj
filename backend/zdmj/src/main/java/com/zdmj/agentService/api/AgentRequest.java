package com.zdmj.agentService.api;

import com.zdmj.llmService.api.ModelHistoryMessage;
import java.util.List;

/**
 * 一轮对话的输入快照，保存当前问题、历史及本轮允许使用的知识范围。
 *
 * @param conversationId 已校验归属的会话编号
 * @param message 当前用户问题，历史中不再重复包含本条消息
 * @param history 按时间正序排列的历史消息
 * @param historyNotice 历史回复完成情况，无需说明时为空字符串
 * @param ragDocumentIds 个人文档范围，null 表示全部，空列表表示关闭，非空列表表示指定文档
 * @param useSystemKnowledge 是否允许检索系统知识库
 */
public record AgentRequest(
        Long conversationId,
        String message,
        List<ModelHistoryMessage> history,
        String historyNotice,
        List<Long> ragDocumentIds,
        boolean useSystemKnowledge) {

    /**
     * 固定本轮对话的历史和文档范围，保留文档编号的顺序和重复值。
     *
     * @param conversationId 已校验归属的会话编号
     * @param message 当前用户问题
     * @param history 有序历史消息
     * @param historyNotice 历史回复完成情况
     * @param ragDocumentIds 个人文档范围，null 表示全部，空列表表示关闭
     * @param useSystemKnowledge 是否允许检索系统知识库
     */
    public AgentRequest {
        history = List.copyOf(history);
        ragDocumentIds = ragDocumentIds == null
                ? null
                : List.copyOf(ragDocumentIds);
    }
}