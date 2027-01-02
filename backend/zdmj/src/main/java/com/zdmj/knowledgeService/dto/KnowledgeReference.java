package com.zdmj.knowledgeService.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.zdmj.knowledgeService.mapper.KnowledgeReferenceDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 知识引用的不可变快照，来源授权由公开解析入口完成；历史 JSON 只读取声明字段。
 *
 * @param documentId 正数文档编号，对应 knowledge_documents.id
 * @param chunkIndex 非负分块编号，历史缺省时为 null
 * @param score 有限余弦相似度，范围 [-1,1]，历史缺省时为 null
 * @param title 展示标题，不含内部文件标识
 * @param snippet 生成时的展示片段
 * @param docCategory 业务分类，可为空
 * @param downloadPath 本人可用原文件的受鉴权路径，不持久化到报告
 */
@JsonDeserialize(using = KnowledgeReferenceDeserializer.class)
public record KnowledgeReference(Long documentId, Integer chunkIndex, Double score, String title,
        String snippet, String docCategory, @JsonIgnore String downloadPath) {

    /**
     * 创建编号、分块位置及得分合法的知识引用。
     *
     * @param documentId 正数文档编号
     * @param chunkIndex 非负分块位置，历史记录可为空
     * @param score 有限余弦相似度，历史记录可为空
     * @param title 公开标题
     * @param snippet 生成时的片段
     * @param docCategory 文档分类
     * @param downloadPath 按当前权限生成的下载路径，禁止写入快照
     */
    public KnowledgeReference {
        if (documentId == null || documentId <= 0 || (chunkIndex != null && chunkIndex < 0)
                || (score != null && (!Double.isFinite(score) || score < -1 || score > 1))) {
            throw new IllegalArgumentException("知识引用编号、分块或得分非法");
        }
    }
}
