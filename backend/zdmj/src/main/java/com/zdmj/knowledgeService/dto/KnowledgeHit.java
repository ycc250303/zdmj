package com.zdmj.knowledgeService.dto;

/**
 * 检索命中的不可变公开结果，正文及来源信息取自同一次查询。
 *
 * @param id 向量编号，对应 knowledge_vectors.id，用于检索评测
 * @param documentId 文档编号
 * @param chunkIndex 分块编号
 * @param content 命中正文，供生成模型使用
 * @param score 余弦相似度
 * @param title 展示标题
 * @param docCategory 业务分类
 * @param downloadPath 本人可用原文件的受鉴权下载路径
 */
public record KnowledgeHit(Long id, Long documentId, Integer chunkIndex, String content, Double score,
        String title, String docCategory, String downloadPath) {
}
