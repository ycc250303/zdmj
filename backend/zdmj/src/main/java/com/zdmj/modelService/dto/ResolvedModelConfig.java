package com.zdmj.modelService.dto;

import java.util.Objects;

import com.zdmj.modelService.enums.ModelCode;

/**
 * 已解析的用户配置。密钥用于构建客户端或生成展示掩码，明文禁止写入日志、响应或缓存。
 *
 * @param model 用户选择的模型，不能为空
 * @param apiKey 解密后的非空白密钥，构造时去除首尾空白
 */
public record ResolvedModelConfig(ModelCode model, String apiKey) {

    /**
     * 创建可用于模型调用的用户配置，拒绝缺失模型或无效密钥。
     *
     * @param model 非空的模型目录项
     * @param apiKey 解密后的非空白密钥
     * @throws NullPointerException 模型为空时抛出
     * @throws IllegalArgumentException 密钥为空或空白时抛出
     */
    public ResolvedModelConfig {
        Objects.requireNonNull(model, "模型不能为空");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("模型密钥不能为空");
        }
        apiKey = apiKey.trim();
    }

    /**
     * 提供隐藏密钥的配置文本表示。
     *
     * @return 仅包含模型信息的文本
     */
    @Override
    public String toString() {
        return "ResolvedModelConfiguration[model=" + model + "]";
    }
}
