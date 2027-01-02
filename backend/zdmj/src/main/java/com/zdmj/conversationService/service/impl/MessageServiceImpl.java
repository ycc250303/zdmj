package com.zdmj.conversationService.service.impl;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.PageParameters;
import com.zdmj.common.model.PageRequests;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.dto.GenerationSnapshot;
import com.zdmj.conversationService.dto.MessageHistory;
import com.zdmj.conversationService.dto.MessageResponse;
import com.zdmj.conversationService.dto.ToolCallRecord;
import com.zdmj.conversationService.entity.Conversation;
import com.zdmj.conversationService.entity.Message;
import com.zdmj.conversationService.enums.MessageGenerationStatusEnum;
import com.zdmj.conversationService.enums.MessageRoleEnum;
import com.zdmj.conversationService.mapper.ConversationMapper;
import com.zdmj.conversationService.mapper.MessageMapper;
import com.zdmj.conversationService.service.ConversationService;
import com.zdmj.conversationService.service.MessageService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 负责会话消息的归属校验、历史查询及问答写入。 */
@RequiredArgsConstructor
@Service
public class MessageServiceImpl implements MessageService {

    private final MessageMapper messageMapper;
    private final ConversationService conversationService;
    private final ConversationMapper conversationMapper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    /**
     * 锁定本人会话，读取指定轮数的历史并原子创建本轮问答。
     *
     * @param actor 已认证操作者
     * @param conversationId 会话编号
     * @param questionText 当前问题
     * @param maxTurns 读取历史问题的最大轮数，必须为正数
     * @return 助手消息编号、写入前的历史和会话配置
     */
    @Override
    public GenerationSnapshot beginGeneration(CurrentActor actor, Long conversationId, String questionText, int maxTurns) {
        if (maxTurns <= 0) {
            throw new IllegalArgumentException("历史轮数必须为正数");
        }
        var snapshot = transactionTemplate.execute(status ->
                insertMessages(conversationId, actor.userId(), questionText, maxTurns));
        if (snapshot == null) {
            throw new IllegalStateException("消息写入未返回结果");
        }
        return snapshot;
    }

    /**
     * 在会话行锁内读取历史并建立关联问答。
     *
     * @param conversationId 会话编号
     * @param userId 本人编号
     * @param questionText 当前问题
     * @param maxTurns 历史问题的最大轮数
     * @return 待提交的问答及历史快照
     */
    private GenerationSnapshot insertMessages(Long conversationId, Long userId, String questionText, int maxTurns) {
        // 1.获取会话
        Conversation conversation = conversationMapper.selectOwnedForUpdate(conversationId, userId);
        if (conversation == null) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND);
        }
        if (messageMapper.hasProcessing(userId, conversationId)) {
            throw new BusinessException(ErrorCode.CONVERSATION_GENERATING);
        }
        // 2.在写入当前问题前按指定轮数读取原始问答
        var history = messageMapper.selectContextHistory(userId, conversationId, maxTurns).stream()
                .map(this::toHistory).toList();
        // 3.更新会话消息计数
        LocalDateTime now = LocalDateTime.now(clock);
        Integer newCount = conversationMapper.incrementMessageCountAndGet(conversationId, userId, 2, now);
        if (newCount == null || newCount < 2) {
            throw new IllegalStateException("锁定会话后消息计数必须更新成功");
        }
        // 4.插入当前问题消息
        Message question = new Message();
        question.setConversationId(conversationId);
        question.setUserId(userId);
        question.setRole(MessageRoleEnum.USER.getCode());
        question.setContent(questionText);
        question.setSequence(newCount - 1);
        insertMessage(question);

        // 5.插入助手回复消息
        Message answer = new Message();
        answer.setConversationId(conversationId);
        answer.setUserId(userId);
        answer.setRole(MessageRoleEnum.ASSISTANT.getCode());
        answer.setContent("");
        answer.setSequence(newCount);
        answer.setReplyToMessageId(question.getId());
        answer.setGenerationStatus(MessageGenerationStatusEnum.PROCESSING.getCode());
        insertMessage(answer);

        // 6.更新会话标题
        if (newCount == 2) {
            String title = questionText.strip().replaceAll("(?U)\\s+", " ");
            if (title.codePointCount(0, title.length()) > 30) {
                title = title.substring(0, title.offsetByCodePoints(0, 30)) + "…";
            }
            if (conversationMapper.updateTitleByIdAndUserId(conversationId, userId, title, now) != 1) {
                throw new IllegalStateException("首次会话标题必须更新一条记录");
            }
        }
        // 7.保留行锁内读取的配置和当前问题写入前的历史
        Long[] ids = conversation.getRagDocumentIds();
        var config = new ConversationConfig(conversation.isUseSystemKnowledge(), ids == null ? null : List.of(ids));
        return new GenerationSnapshot(answer.getId(), history, config);
    }

    /**
     * 将历史消息的角色与生成状态转换为对应枚举。
     *
     * @param message 历史问答记录
     * @return 保留原文和状态的历史消息
     */
    private MessageHistory toHistory(Message message) {
        var role = MessageRoleEnum.fromCode(message.getRole());
        if (role == MessageRoleEnum.USER) {
            return new MessageHistory(role, message.getContent(), null);
        }
        if (role != MessageRoleEnum.ASSISTANT) {
            throw new IllegalStateException("历史问答角色非法");
        }
        var state = MessageGenerationStatusEnum.fromCode(message.getGenerationStatus());
        if (state == MessageGenerationStatusEnum.PROCESSING) {
            throw new IllegalStateException("历史回复仍在生成");
        }
        return new MessageHistory(role, message.getContent(), state);
    }

    /**
     * 写入单条消息并校验回填编号，无返回值。
     *
     * @param message 待写入消息
     */
    private void insertMessage(Message message) {
        if (messageMapper.insert(message) != 1) {
            throw new BusinessException(ErrorCode.MESSAGE_CREATE_FAILED);
        }
        if (message.getId() == null) {
            throw new IllegalStateException("消息写入后必须回填编号");
        }
    }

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
    @Override
    public boolean finishGeneration(CurrentActor actor, Long conversationId, Long assistantMessageId,
            String content, MessageGenerationStatusEnum state, List<ToolCallRecord> toolCalls) {
        if (state != MessageGenerationStatusEnum.COMPLETED && state != MessageGenerationStatusEnum.FAILED
                && state != MessageGenerationStatusEnum.CANCELLED) {
            throw new IllegalArgumentException("助手回复终态非法");
        }
        Boolean saved = transactionTemplate.execute(status -> {
            if (conversationMapper.selectOwnedForUpdate(conversationId, actor.userId()) == null) {
                return false;
            }
            int rows = messageMapper.finishAssistant(assistantMessageId, actor.userId(), conversationId,
                    content, state.getCode(), toolCalls);
            if (rows != 1) {
                throw new IllegalStateException("生成中的助手回复必须更新一条记录");
            }
            return true;
        });
        if (saved == null) {
            throw new IllegalStateException("结束保存事务未返回结果");
        }
        return saved;
    }

    /** 单实例服务就绪前恢复中断的生成，无参数，无返回值。 */
    @EventListener(ApplicationStartedEvent.class)
    public void recoverInterruptedGenerations() {
        transactionTemplate.executeWithoutResult(status -> messageMapper.recoverInterrupted());
    }

    /**
     * 获取会话消息列表
     *
     * @param actor          已认证操作者，包含用户编号
     * @param conversationId 会话 ID
     * @param page           页码
     * @param limit          每页条数
     * @return 消息列表
     */
    @Override
    public PageDTO<MessageResponse> getMessagesByConversationId(CurrentActor actor, Long conversationId, Integer page,
            Integer limit) {
        conversationService.requireOwned(actor, conversationId);
        PageParameters paging = PageRequests.normalize(page, limit);
        var mpPage = messageMapper.selectPageByConversationId(PageRequests.toPage(paging), conversationId);
        List<MessageResponse> list = mpPage.getRecords().stream().map(this::convertToResponse).toList();
        return PageRequests.toResponse(mpPage, list);
    }

    /**
     * 构造历史消息响应，未记录工具调用的消息返回空列表。
     * @param message 分页查询得到的消息
     * @return 带工具快照的消息响应
     */
    private MessageResponse convertToResponse(Message message) {
        List<ToolCallRecord> toolCalls = message.getToolCalls() == null ? List.of() : message.getToolCalls();
        return new MessageResponse(message.getId(), message.getConversationId(), message.getUserId(),
                message.getRole(), message.getContent(), toolCalls, message.getSequence(), message.getCreatedAt());
    }
}
