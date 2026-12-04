package com.zdmj.aiService.service.impl;

import com.zdmj.aiService.api.EmbeddingGateway;
import com.zdmj.aiService.support.ModelClientFactory;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import java.util.List;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.util.Assert;

/**
 * 提供用户业务和系统导入的文本向量化入口，负责装配平台嵌入模型、校验调用输入及检查结果数量。
 */
@Service
@Import(ModelClientFactory.class)
@EnableConfigurationProperties({OpenAiCommonProperties.class, OpenAiEmbeddingProperties.class})
public class EmbeddingGatewayImpl implements EmbeddingGateway {

    private final EmbeddingModel embeddingModel;

    /**
     * 创建使用平台嵌入模型的文本向量化网关。
     * 
     * @param embeddingModel 由应用容器提供的平台嵌入模型
     */
    public EmbeddingGatewayImpl(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    /**
     * 在应用尚未提供嵌入模型时，创建并注册平台文本向量模型。
     *
     * @param common 平台模型服务的公共地址与密钥配置
     * @param embedding 平台嵌入专属配置，包含可覆盖的地址、密钥及嵌入模型选项
     * @param clients 负责创建模型和管理共享网络资源的工厂
     * @return 使用已校验的平台配置创建的嵌入模型
     * @throws IllegalArgumentException 有效的平台服务地址或密钥为空时抛出
     */
    @Bean
    @ConditionalOnMissingBean(EmbeddingModel.class)
    public static OpenAiEmbeddingModel platformEmbeddingModel(OpenAiCommonProperties common,
            OpenAiEmbeddingProperties embedding, ModelClientFactory clients) {
        // 1.读取平台专属配置，缺省字段沿用公共 OpenAI 配置。
        String baseUrl = StringUtils.hasText(embedding.getBaseUrl()) ? embedding.getBaseUrl() : common.getBaseUrl();
        String apiKey = StringUtils.hasText(embedding.getApiKey()) ? embedding.getApiKey() : common.getApiKey();
        // 2.校验有效的平台地址和密钥，缺失时立即终止应用启动。
        Assert.hasText(baseUrl, "平台嵌入服务地址不能为空");
        Assert.hasText(apiKey, "平台嵌入密钥不能为空");
        // 3.使用配置的模型名称和维度，通过工厂创建平台嵌入模型。
        return clients.buildEmbeddingModel(baseUrl, apiKey, embedding.toOptions());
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
        requireUserId(actor);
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

    /**
     * 校验当前操作者存在，并取得其用户编号。
     *
     * @param actor 当前操作者，用户编号由操作者对象的构造规则保证有效
     * @return 当前操作者的用户编号
     * @throws BusinessException 当前操作者缺失时抛出用户未登录异常
     */
    private static Long requireUserId(CurrentActor actor) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.USER_NOT_LOGIN);
        }
        return actor.userId();
    }
}
