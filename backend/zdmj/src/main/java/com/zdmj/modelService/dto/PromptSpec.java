package com.zdmj.modelService.dto;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.util.Assert;

/**
 * 描述单次模型调用选择的提示词及变量，固定变量映射以隔离不同请求。
 *
 * @param name 必填的 Langfuse 提示词完整名称，岗位模板包含岗位方向
 * @param variables 非空变量映射，允许空映射及空值，变量对象由调用方保证稳定
 */
public record PromptSpec(String name, Map<String, Object> variables) {

    /**
     * 创建提示词配置并复制变量映射，保留映射中的空值。
     *
     * @param name 非空白的提示词完整名称
     * @param variables 非空变量映射，缺少必需变量时由渲染阶段报错
     * @throws IllegalArgumentException 提示词名称为空或空白时抛出
     * @throws NullPointerException 变量映射为空时抛出
     */
    public PromptSpec {
        Assert.hasText(name, "提示词名称不能为空");
        variables = Collections.unmodifiableMap(new LinkedHashMap<>(
                Objects.requireNonNull(variables, "提示词变量映射不能为空")));
    }

    /**
     * 构造无额外变量的提示词配置。
     *
     * @param name 非空白的提示词完整名称
     */
    public PromptSpec(String name) {
        this(name, Map.of());
    }
}
