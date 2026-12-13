package com.zdmj.knowledgeService.dto;

import com.zdmj.knowledgeService.entity.KnowledgeVector;
import java.util.List;

/**
 * 保存向量准备结果，供个人文件替换和系统资料发布使用。
 * @param source 本次待发布的来源
 * @param reuseVectors 是否保留原片段及向量化完成时间，由准备阶段决定
 * @param chunkCount 发布后的片段总数，复用时沿用原记录
 * @param rows 待写入的新片段，复用时为空列表
 */
public record PreparedKnowledgeDocument(KnowledgeDocumentSource source, boolean reuseVectors,
        int chunkCount, List<KnowledgeVector> rows) {
    /**
     * 创建待发布文档，复制片段列表结构。
     * @param source 待发布来源
     * @param reuseVectors 是否复用原向量
     * @param chunkCount 发布后的片段总数
     * @param rows 本次需要写入的新片段
     */
    public PreparedKnowledgeDocument {
        rows = List.copyOf(rows);
    }
}
