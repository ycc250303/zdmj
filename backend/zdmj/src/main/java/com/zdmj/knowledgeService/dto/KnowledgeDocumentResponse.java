package com.zdmj.knowledgeService.dto;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 知识文档保存、处理、详情和分页共用的公开响应，隐藏内部文件标识。
 *
 * @param id 文档ID
 * @param content 原文件下载标识
 * @param fileStatus 原文件状态：0 写入中、1 可用、2 写入失败、3 删除中。
 * @param title 文档标题
 * @param embeddingStatus 向量化状态：PENDING、RUNNING、SUCCESS、FAILED；未知或未设置时为 null
 * @param lastEmbeddedAt 最后向量化时间
 * @param lastError 最后向量化错误信息
 * @param searchable 当前文件及向量是否可用于检索
 * @param metadata 文档元数据
 */
public record KnowledgeDocumentResponse(
        Long id,
        String content,
        Integer fileStatus,
        String title,
        String embeddingStatus,
        LocalDateTime lastEmbeddedAt,
        String lastError,
        Map<String, Object> metadata,
        boolean searchable) {

    /** 复制集合结构，保留既有空值和元素语义。 */
    public KnowledgeDocumentResponse {
        metadata = metadata == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
