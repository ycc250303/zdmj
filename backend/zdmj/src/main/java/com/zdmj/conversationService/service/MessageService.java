package com.zdmj.conversationService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.model.PageDTO;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.conversationService.dto.MessageResponse;
import com.zdmj.conversationService.dto.ToolCallRecord;
import com.zdmj.conversationService.enums.MessageGenerationStatusEnum;
import java.util.List;

/** 管理会话消息的读取、问答写入和回复终态。 */
public interface MessageService {

    /**
     * 按消息序号升序分页查询本人会话消息。
     *
     * @param actor 已认证操作者
     * @param conversationId 会话编号
     * @param page 页码
     * @param limit 每页条数
     * @return 消息分页结果
     */
    PageDTO<MessageResponse> getMessagesByConversationId(CurrentActor actor, Long conversationId,
            Integer page, Integer limit);

    /**
     * 锁定本人会话，读取指定轮数的历史并原子创建本轮问答。
     *
     * @param actor 已认证操作者
     * @param conversationId 会话编号
     * @param questionText 当前问题
     * @param maxTurns 读取历史问题的最大轮数，必须为正数
     * @return 助手消息编号、写入前的历史和会话配置
     */
    ConversationTurn beginGeneration(CurrentActor actor, Long conversationId, String questionText, int maxTurns);

    /**
     * 保存本人会话中生成中的助手回复及工具记录。
     *
     * @param actor 已认证操作者
     * @param conversationId 会话编号
     * @param assistantMessageId 助手消息编号
     * @param content 实际收到的正文，允许为空字符串
     * @param state 生成结果，仅允许完成、失败或取消
     * @param toolCalls 按调用顺序排列的工具记录
     * @return 保存成功返回 true，未找到本人会话时返回 false
     */
    boolean finishGeneration(CurrentActor actor, Long conversationId, Long assistantMessageId,
            String content, MessageGenerationStatusEnum state, List<ToolCallRecord> toolCalls);
}
