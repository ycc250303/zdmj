package com.zdmj.knowledgeService.service.impl;

import com.zdmj.knowledgeService.service.EmbeddingService;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import java.util.List;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 提供用户业务和系统导入的文本向量化入口，负责校验输入、调用平台嵌入模型和检查返回数量。
 */
@Service
public class EmbeddingServiceImpl implements EmbeddingService {

    private final EmbeddingModel embeddingModel;

    /**
     * 创建使用平台嵌入模型的文本向量化服务。
     *
     * @param embeddingModel 由应用容器提供的平台嵌入模型
     */
    public EmbeddingServiceImpl(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    /**
     * 为当前用户的业务文本计算向量。
     *
     * @param actor 当前操作者，不能为空
     * @param texts 待计算向量的文本列表，不能为空且不能包含空白文本
     * @return 与输入文本顺序一致的向量列表
     * @throws BusinessException 当前操作者缺失时抛出用户未登录异常
     * @throws IllegalArgumentException 文本列表为空或含空白文本时抛出
     * @throws IllegalStateException 模型返回结果为空或数量与文本数量不一致时抛出
     */
    @Override
    public List<float[]> embed(CurrentActor actor, List<String> texts) {
        // 1.校验当前操作者，再通过平台模型计算文本向量。
        if (actor == null) {
            throw new BusinessException(ErrorCode.USER_NOT_LOGIN);
        }
        return embedTexts(texts);
    }

    /**
     * 为服务器系统资料导入计算文本向量。
     *
     * @param texts 待计算向量的系统资料文本列表，不能为空且不能包含空白文本
     * @return 与输入文本顺序一致的向量列表
     * @throws IllegalArgumentException 文本列表为空或含空白文本时抛出
     * @throws IllegalStateException 模型返回结果为空或数量与文本数量不一致时抛出
     */
    @Override
    public List<float[]> embedSystem(List<String> texts) {
        return embedTexts(texts);
    }

    /**
     * 调用平台嵌入模型计算文本向量，并校验返回结果数量。
     *
     * @param texts 待计算向量的文本列表，不能为空且不能包含空白文本
     * @return 与输入文本顺序一致且数量相同的向量列表
     * @throws IllegalArgumentException 文本列表为空或含空白文本时抛出
     * @throws IllegalStateException 模型返回结果为空或数量与文本数量不一致时抛出
     */
    private List<float[]> embedTexts(List<String> texts) {
        // 1.校验文本列表及每项文本，避免向模型发送无效输入。
        if (texts == null || texts.isEmpty() || texts.stream().anyMatch(text -> !StringUtils.hasText(text))) {
            throw new IllegalArgumentException("嵌入文本不能为空");
        }
        // 2.调用平台模型，并校验返回向量数量与输入文本数量一致。
        List<float[]> vectors = embeddingModel.embed(texts);
        if (vectors == null || vectors.size() != texts.size()) {
            throw new IllegalStateException("嵌入结果数量与文本数量不一致");
        }
        return vectors;
    }
}
