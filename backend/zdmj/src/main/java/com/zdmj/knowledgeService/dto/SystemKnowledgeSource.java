package com.zdmj.knowledgeService.dto;

/**
 * 保存系统资料的清单信息及通过摘要校验的正文来源。
 * @param path 仓库内 docs 相对路径
 * @param title 标题，最多 500 个 UTF-16 代码单元
 * @param url 固定提交的原文地址
 * @param commit 上游 40 位 Git 提交编号
 * @param document 已绑定本次正文快照的文档来源
 */
public record SystemKnowledgeSource(String path, String title, String url, String commit,
        KnowledgeDocumentSource document) {
}
