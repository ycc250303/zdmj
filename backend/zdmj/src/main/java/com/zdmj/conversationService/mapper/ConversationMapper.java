package com.zdmj.conversationService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.entity.Conversation;
import java.time.LocalDateTime;
import java.util.Arrays;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 维护会话及其行锁、消息计数和检索配置。
 */
@Mapper
public interface ConversationMapper extends BaseMapper<Conversation> {

    /**
     * 从会话中提取系统知识库开关和个人文档检索范围。
     *
     * @param conversation 包含检索配置的会话
     * @return 会话检索配置，文档编号为 null 表示全部，空列表表示关闭个人检索
     */
    static ConversationConfig toConfig(Conversation conversation) {
        Long[] ids = conversation.getRagDocumentIds();
        return new ConversationConfig(conversation.isUseSystemKnowledge(), ids == null ? null : Arrays.asList(ids));
    }

    /**
     * 仅查询会话身份，避免在权限检查时解析检索配置。
     *
     * @param conversationId 会话编号
     * @return 仅含编号与用户编号的会话，不存在时为 null
     */
    Conversation selectIdentity(@Param("conversationId") Long conversationId);

    /**
     * 锁定当前用户的会话，供配置更新、消息准备、结束保存和删除共用。
     *
     * @param conversationId 会话编号
     * @param userId 当前用户编号
     * @return 锁定时的消息数、配置版本与检索范围，未找到时为 null
     */
    Conversation selectOwnedForUpdate(@Param("conversationId") Long conversationId,
            @Param("userId") Long userId);

    /**
     * 原子递增消息计数并返回最新 message_count。
     *
     * @param conversationId 会话ID
     * @param userId         用户ID（权限隔离）
     * @param delta          递增值（本场景固定为2）
     * @param now 同一次写入的应用时间，用于最后消息时间和更新时间
     * @return 更新后的 message_count；如果会话不存在或无权限，返回 null
     */
    Integer incrementMessageCountAndGet(
            @Param("conversationId") Long conversationId,
            @Param("userId") Long userId,
            @Param("delta") int delta,
            @Param("now") LocalDateTime now);

    /**
     * 仅更新会话标题，避免回写旧的 message_count。
     *
     * @param conversationId 会话ID
     * @param userId         用户ID（权限隔离）
     * @param title          会话标题
     * @param now 应用时钟生成的更新时间
     * @return 影响行数
     */
    int updateTitleByIdAndUserId(
            @Param("conversationId") Long conversationId,
            @Param("userId") Long userId,
            @Param("title") String title,
            @Param("now") LocalDateTime now);

    /**
     * 在会话未发出首条消息且配置版本匹配时替换检索范围。
     *
     * @param conversationId 会话编号
     * @param userId 当前用户编号
     * @param config 包含完整检索范围和原版本的会话
     * @param now 更新时间
     * @return 影响行数；已开始对话时为 0
     */
    int updateConfigByIdAndUserId(
            @Param("conversationId") Long conversationId,
            @Param("userId") Long userId,
            @Param("config") Conversation config,
            @Param("now") LocalDateTime now);
}
