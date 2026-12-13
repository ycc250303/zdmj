package com.zdmj.knowledgeService.config;

import com.openai.client.OpenAIClientImpl;
import com.zdmj.common.config.OpenAiClientResources;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.openai.autoconfigure.OpenAiCommonProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingProperties;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.transformer.splitter.TextSplitter;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/**
 * 为知识文档处理和检索配置文本分块器与平台嵌入模型。
 */
@Configuration
@EnableConfigurationProperties({KnowledgeDocumentConfig.class, OpenAiCommonProperties.class, OpenAiEmbeddingProperties.class})
public class EmbeddingConfig {

    /** 平台嵌入连接超时，单位为毫秒。 */
    private static final int EMBEDDING_CONNECT_TIMEOUT_MS = 10_000;
    /** 平台嵌入读取超时，单位为毫秒。 */
    private static final int EMBEDDING_READ_TIMEOUT_MS = 120_000;

    /**
     * 在应用尚未提供嵌入模型时，创建并注册平台文本向量模型。
     *
     * @param common 平台模型服务的公共地址与密钥配置
     * @param embedding 平台嵌入专属配置，包含可覆盖的地址、密钥及嵌入模型选项
     * @param resources 应用共享的模型连接资源
     * @param observationRegistry 记录嵌入模型调用的观测注册表
     * @return 使用已校验的平台配置创建的嵌入模型
     * @throws IllegalArgumentException 有效的平台服务地址或密钥为空时抛出
     */
    @Bean
    @ConditionalOnMissingBean(EmbeddingModel.class)
    public OpenAiEmbeddingModel platformEmbeddingModel(OpenAiCommonProperties common,
            OpenAiEmbeddingProperties embedding, OpenAiClientResources resources, ObservationRegistry observationRegistry) {
        // 1.读取平台专属配置，缺省字段沿用公共 OpenAI 配置。
        String baseUrl = StringUtils.hasText(embedding.getBaseUrl()) ? embedding.getBaseUrl() : common.getBaseUrl();
        String apiKey = StringUtils.hasText(embedding.getApiKey()) ? embedding.getApiKey() : common.getApiKey();
        // 2.校验有效的平台地址和密钥，缺失时立即终止应用启动。
        Assert.hasText(baseUrl, "平台嵌入服务地址不能为空");
        Assert.hasText(apiKey, "平台嵌入密钥不能为空");
        // 3.使用独立的嵌入超时和平台凭据，复用应用连接资源。
        var options = resources.clientOptions(baseUrl, apiKey, EMBEDDING_CONNECT_TIMEOUT_MS, EMBEDDING_READ_TIMEOUT_MS);
        return OpenAiEmbeddingModel.builder()
                .openAiClient(new OpenAIClientImpl(options))
                .options(embedding.toOptions()).observationRegistry(observationRegistry).build();
    }

    /**
     * 创建知识文档分块器，无参数。
     *
     * <p>目标片段大小为 800 token，标点切分位置超过 350 个字符时允许按该位置截取。
     * 保留非空短片段，持续切分全部文本；输入总量由知识文档提取上限约束。</p>
     *
     * @return 知识文档分块器
     */
    @Bean
    public TextSplitter textSplitter() {
        return TokenTextSplitter.builder()
                .withChunkSize(800)
                .withMinChunkSizeChars(350)
                .withMinChunkLengthToEmbed(0)
                .withMaxNumChunks(Integer.MAX_VALUE)
                .withKeepSeparator(true)
                .build();
    }
}
