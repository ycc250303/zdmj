package com.zdmj.knowledgeService.service;

import java.util.List;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;

/**
 * 为知识文档、系统资料和检索问题提供文本向量化能力，统一使用平台凭据。
 */
public interface EmbeddingService {

    /**
     * 为服务器命令行导入计算平台向量。
     * @param texts 非空且不含空白项的文本列表
     * @return 与文本顺序一致的向量；结果数量非法时立即失败
     */
    List<float[]> embedSystem(List<String> texts);

    /**
     * 按文本顺序计算向量。
     *
     * @param actor 当前操作者，缺失时抛出 {@link ErrorCode#USER_NOT_LOGIN}
     * @param texts 待嵌入文本，空列表或空白项抛出 {@link IllegalArgumentException}
     * @return 与 {@code texts} 顺序一致的向量
     * @throws BusinessException        用户未登录
     * @throws IllegalArgumentException 文本列表为空或含空白项
     * @throws IllegalStateException    嵌入结果数量与文本数量不一致
     */
    List<float[]> embed(CurrentActor actor, List<String> texts);
}
