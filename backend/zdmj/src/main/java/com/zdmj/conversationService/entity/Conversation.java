package com.zdmj.conversationService.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.zdmj.common.model.BaseEntity;
import java.time.LocalDateTime;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.apache.ibatis.type.ArrayTypeHandler;
import org.apache.ibatis.type.JdbcType;

/** 会话表 conversations 中的归属、检索配置与消息统计。 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "conversations", autoResultMap = true)
public class Conversation extends BaseEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 用户ID（逻辑外键：users.id）
     */
    private Long userId;

    /**
     * 对话标题
     */
    private String title;

    /** 是否启用系统知识库，对应 use_system_knowledge，默认关闭。 */
    private boolean useSystemKnowledge;

    /** 个人文档编号，对应 rag_document_ids，null 检索全部，空数组关闭个人检索。 */
    @TableField(jdbcType = JdbcType.ARRAY, typeHandler = ArrayTypeHandler.class)
    private Long[] ragDocumentIds;

    /** 检索配置版本，对应 config_version，从零开始，每次成功替换后递增。 */
    private long configVersion;

    /**
     * 消息总数
     */
    private Integer messageCount;

    /**
     * 最后一条消息时间
     */
    private LocalDateTime lastMessageAt;
}
