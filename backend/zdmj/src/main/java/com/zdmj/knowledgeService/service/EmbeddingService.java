package com.zdmj.knowledgeService.service;

import java.util.List;

/**
 * 为知识文档、系统资料和检索问题提供文本向量化能力，统一使用平台凭据。
 */
public interface EmbeddingService {

    /**
     * 按文本顺序计算向量。
     *
     * @param texts 待嵌入文本，空列表或空白项抛出 {@link IllegalArgumentException}
     * @return 与 {@code texts} 顺序一致的向量
     * @throws IllegalArgumentException 文本列表为空或含空白项
     * @throws IllegalStateException    嵌入结果数量与文本数量不一致
     */
    List<float[]> embed(List<String> texts);
}
