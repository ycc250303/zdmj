package com.zdmj.knowledgeService.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.zdmj.common.model.BaseEntity;
import com.zdmj.knowledgeService.enums.KnowledgeEmbeddingStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeFileStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 映射 knowledge_documents，记录文档归属、来源和处理状态，判断当前版本能否检索。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "knowledge_documents", autoResultMap = true)
public class KnowledgeDocument extends BaseEntity {
    /**
     * 文档主键，对应 id，由数据库生成。
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 文档使用范围，对应 scope；码值由 {@link KnowledgeScopeEnum} 维护，创建时明确赋值。 */
    private Integer scope;

    /**
     * 文档所有者，对应 user_id，私有文档为所属用户编号，公共资料为空。
     */
    private Long userId;
    
    /**
     * 来源标识对应 content，私有文档为 user-{id}/{uuid}.pdf 或 .md 相对标识；系统资料为稳定来源路径。
     */
    private String content;

    /** 原文件状态，对应 file_status，码值由 {@link KnowledgeFileStatusEnum} 维护。 */
    private Integer fileStatus;

    /**
     * 文档标题，对应 title，最多 500 个字符。
     */
    private String title;

    /**
     * 私有原文件或系统清理正文的 SHA-256，对应 content_hash，为64位十六进制摘要。
     */
    private String contentHash;

    /**
     * 文档向量化状态，对应 embedding_status，码值见 {@link KnowledgeEmbeddingStatusEnum}。
     */
    private Integer embeddingStatus;

    /**
     * 已发布片段数，对应 chunk_count，尚未生成时为零。
     */
    private Integer chunkCount;

    /**
     * 最近一次向量化完成时间，对应 last_embedded_at，复用片段时保持原值。
     */
    private LocalDateTime lastEmbeddedAt;

    /**
     * 最近一次向量化错误信息，对应 last_error，处理成功时为空。
     */
    private String lastError;

    /**
     * 非空文档元数据，对应 metadata，保存用户文件信息或系统资料来源及导入批次。
     */
    @TableField(typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> metadata;

    /**
     * 判断当前版本是否可供检索，无参数。
     * @return 文件可用且向量化成功时为真
     */
    public boolean searchable() {
        return fileStatus == KnowledgeFileStatusEnum.READY.code()
                && embeddingStatus == KnowledgeEmbeddingStatusEnum.SUCCESS.getCode();
    }
}
