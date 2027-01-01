package com.zdmj.conversationService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.PageRequests;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.dto.ConversationDeletedEvent;
import com.zdmj.conversationService.dto.ConversationResponse;
import com.zdmj.conversationService.entity.Conversation;
import com.zdmj.conversationService.entity.Message;
import com.zdmj.conversationService.mapper.ConversationMapper;
import com.zdmj.conversationService.mapper.MessageMapper;
import com.zdmj.conversationService.service.ConversationService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Arrays;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 维护会话、检索范围及关联消息。
 */
@RequiredArgsConstructor
@Service
public class ConversationServiceImpl implements ConversationService {

    private final ConversationMapper conversationMapper;
    private final MessageMapper messageMapper;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    /**
     * 创建会话。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param config 完整检索范围，必须指定系统知识库开关和个人文档范围
     * @return 新会话
     * @throws BusinessException 未成功插入会话记录
     */
    @Override
    public ConversationResponse create(CurrentActor actor, ConversationConfig config) {
        Conversation conversation = new Conversation();
        applyConfig(conversation, config);
        conversation.setUserId(actor.userId());
        conversation.setMessageCount(0);
        if (conversationMapper.insert(conversation) != 1) {
            throw new BusinessException(ErrorCode.CONVERSATION_CREATE_FAILED);
        }
        if (conversation.getId() == null) {
            throw new IllegalStateException("会话创建后必须回填编号");
        }
        return convertToResponse(conversation);
    }

    /**
     * 获取会话。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话编号
     * @return 会话
     * @throws BusinessException 编号为空、会话不存在或无权访问
     */
    @Override
    public ConversationResponse getById(CurrentActor actor, Long id) {
        if (id == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "会话ID不能为空");
        }
        return convertToResponse(checkOwner(actor, conversationMapper.selectById(id)));
    }

    /**
     * 确认会话存在且属于当前用户。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话编号
     * @return 当前用户的会话编号和归属信息
     * @throws BusinessException 编号为空、会话不存在或无权访问
     */
    public Conversation requireOwned(CurrentActor actor, Long id) {
        if (id == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "会话ID不能为空");
        }
        return checkOwner(actor, conversationMapper.selectIdentity(id));
    }

    /**
     * 校验查询结果的会话归属。
     *
     * @param actor 当前用户
     * @param conversation 查询到的会话
     * @return 归属当前用户的会话
     */
    private Conversation checkOwner(CurrentActor actor, Conversation conversation) {
        if (conversation == null) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND);
        }
        if (!conversation.getUserId().equals(actor.userId())) {
            throw new BusinessException(ErrorCode.NO_PERMISSION);
        }
        return conversation;
    }

    /**
     * 按用户归属分页查询会话，按更新时间和编号倒序，默认每页20条、上限100条。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param page 页码，缺省或非正数时为1
     * @param limit 每页数量，缺省或非正数时为20，最多100
     * @return 当前页会话及分页统计
     */
    @Override
    public PageDTO<ConversationResponse> getByPage(CurrentActor actor, Integer page, Integer limit) {
        var result = conversationMapper.selectPage(PageRequests.toPage(PageRequests.normalize(page, limit)),
                new LambdaQueryWrapper<Conversation>().eq(Conversation::getUserId, actor.userId())
                        .orderByDesc(Conversation::getUpdatedAt).orderByDesc(Conversation::getId));
        return PageDTO.from(result, result.getRecords().stream().map(this::convertToResponse).toList());
    }

    /**
     * 更新会话标题。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话编号
     * @param title 新标题
     * @return 更新后的会话
     * @throws BusinessException 标题为空或超过255个Unicode码点、会话不存在或无权访问
     */
    @Override
    public ConversationResponse updateTitle(CurrentActor actor, Long id, String title) {
        if (title == null || title.trim().isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "会话标题不能为空");
        }
        String trimmedTitle = title.trim();
        if (trimmedTitle.codePointCount(0, trimmedTitle.length()) > 255) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "会话标题最多允许255个字符");
        }
        requireOwned(actor, id);
        int rows = conversationMapper.updateTitleByIdAndUserId(id, actor.userId(), trimmedTitle, LocalDateTime.now(clock));
        if (rows != 1) {
            throw new BusinessException(ErrorCode.CONVERSATION_UPDATE_FAILED);
        }
        return convertToResponse(requireById(id));
    }

    /**
     * 锁定会话并校验版本，在首条消息发出前替换完整检索配置。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话编号
     * @param config 完整检索范围
     * @param configVersion 最近读取的配置版本
     * @return 更新后的会话
     * @throws BusinessException 配置为空或非法、会话不存在、无权访问、版本过期或已有消息
     * @throws IllegalStateException 锁定后更新行数异常
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConversationResponse updateConfig(CurrentActor actor, Long id, ConversationConfig config, long configVersion) {
        if (config == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "会话配置不能为空");
        }
        requireOwned(actor, id);
        Conversation conversation = conversationMapper.selectOwnedForUpdate(id, actor.userId());
        if (conversation == null) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND);
        }
        if (conversation.getMessageCount() > 0) {
            throw new BusinessException(ErrorCode.CONVERSATION_CONFIG_LOCKED);
        }

        if (conversation.getConfigVersion() != configVersion) {
            throw new BusinessException(ErrorCode.CONVERSATION_CONFIG_CONFLICT);
        }
        applyConfig(conversation, config);
        int rows = conversationMapper.updateConfigByIdAndUserId(id, actor.userId(), conversation, LocalDateTime.now(clock));
        if (rows != 1) {
            throw new IllegalStateException("锁定会话后配置必须更新一条记录，conversationId=" + id + "，rows=" + rows);
        }
        return convertToResponse(requireById(id));
    }

    /**
     * 读取更新后的会话。
     *
     * @param id 已更新的会话编号
     * @return 最新会话
     */
    private Conversation requireById(Long id) {
        Conversation refreshed = conversationMapper.selectById(id);
        if (refreshed == null) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND);
        }
        return refreshed;
    }

    /**
     * 删除会话及该用户在此会话下的消息。
     * 先锁定会话，与消息准备及结束保存串行执行，两张表在同一事务中删除。
     * 提交成功后取消活动生成；删除回滚时生成继续。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话编号
     * @throws BusinessException 会话不存在、无权访问，或会话行没有删除
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(CurrentActor actor, Long id) {
        requireOwned(actor, id);
        Long userId = actor.userId();
        if (conversationMapper.selectOwnedForUpdate(id, userId) == null) {
            throw new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND);
        }
        // 删除消息
        messageMapper.delete(new LambdaQueryWrapper<Message>()
                .eq(Message::getConversationId, id)
                .eq(Message::getUserId, userId));
        // 删除会话
        int deleted = conversationMapper.delete(new LambdaQueryWrapper<Conversation>()
                .eq(Conversation::getId, id)
                .eq(Conversation::getUserId, userId));
        if (deleted != 1) {
            throw new BusinessException(ErrorCode.CONVERSATION_DELETE_FAILED);
        }
        events.publishEvent(new ConversationDeletedEvent(actor, id));
    }

    /**
     * 将完整检索范围写入会话字段，无返回值。
     *
     * @param conversation 目标会话
     * @param config 待保存的检索范围
     */
    private static void applyConfig(Conversation conversation, ConversationConfig config) {
        conversation.setUseSystemKnowledge(config.useSystemKnowledge());
        conversation.setRagDocumentIds(config.ragDocumentIds() == null ? null : config.ragDocumentIds().toArray(Long[]::new));
    }

    /**
     * 构造包含当前检索范围及版本的会话响应。
     *
     * @param conversation 已读取的会话
     * @return 会话详情
     */
    private ConversationResponse convertToResponse(Conversation conversation) {
        Long[] ids = conversation.getRagDocumentIds();
        var config = new ConversationConfig(conversation.isUseSystemKnowledge(), ids == null ? null : Arrays.asList(ids));
        return new ConversationResponse(conversation.getId(), conversation.getUserId(),
                conversation.getTitle(), config, conversation.getConfigVersion(), conversation.getMessageCount(),
                conversation.getLastMessageAt());
    }
}
