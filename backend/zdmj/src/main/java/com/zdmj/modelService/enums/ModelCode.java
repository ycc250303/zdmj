package com.zdmj.modelService.enums;

import java.util.Map;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIncludeProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.experimental.Accessors;

import org.springframework.util.StringUtils;

import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;

/**
 * 可选对话模型。{@code code} 为配置与接口中的模型码，{@code apiModelName} 为供应商模型名。
 */
@Getter
@Accessors(fluent = true)
@JsonFormat(shape = JsonFormat.Shape.OBJECT)
@JsonIncludeProperties({"code", "displayName"})
public enum ModelCode {

    QWEN_PLUS("qwen3.8-flash", "通义千问 3.8 Flash",
            "https://dashscope.aliyuncs.com/compatible-mode", "qwen3.8-flash"),
    QWEN_MAX("qwen3.8-max", "通义千问 3.8 Max",
            "https://dashscope.aliyuncs.com/compatible-mode", "qwen3.8-max"),
    DEEPSEEK_FLASH("deepseek-flash", "DeepSeek V4.1 Flash",
            "https://api.deepseek.com", "deepseek-flash"),
    DEEPSEEK_PRO("deepseek-v4-pro", "DeepSeek V4 Pro (2026-04-24)",
            "https://api.deepseek.com", "deepseek-v4-pro");

    /**
     * 获取配置保存与接口传递使用的规范模型编号。
     *
     * <p>输入参数：无。
     *
     * @return 规范模型编号
     */
    @JsonProperty("code")
    private final String code;

    /**
     * 获取用户选择模型时展示的名称。
     *
     * <p>输入参数：无。
     *
     * @return 模型展示名称
     */
    @JsonProperty("displayName")
    private final String displayName;

    /**
     * 获取供应商模型服务的根地址。
     *
     * <p>输入参数：无。
     *
     * @return 不包含版本后缀和末尾斜线的根地址
     */
    private final String baseUrl;

    /**
     * 获取模型调用请求使用的实际模型名称。
     *
     * <p>输入参数：无。
     *
     * @return 供应商识别的模型名称
     */
    private final String apiModelName;

    /**
     * 定义用户可选模型及其供应商调用信息。
     *
     * @param code 配置持久化和接口传递使用的规范模型编号
     * @param displayName 设置页面展示名称
     * @param baseUrl 不包含版本后缀和末尾斜线的供应商根地址
     * @param apiModelName 发送给供应商的实际模型名称
     */
    ModelCode(String code, String displayName, String baseUrl, String apiModelName) {
        this.code = code;
        this.displayName = displayName;
        this.baseUrl = baseUrl;
        this.apiModelName = apiModelName;
    }

    /**
     * 获取当前模型关闭思考模式所需的供应商扩展参数。
     *
     * @return 当前目录项对应的不可修改参数映射
     */
    public Map<String, Object> thinkingDisabledExtraBody() {
        return switch (this) {
            case QWEN_PLUS, QWEN_MAX -> Map.of("enable_thinking", false);
            case DEEPSEEK_FLASH, DEEPSEEK_PRO -> Map.of("thinking", Map.of("type", "disabled"));
        };
    }

    /**
     * 按当前模型目录的编号解析模型，忽略大小写和首尾空白。
     *
     * @param modelCode 当前目录中的模型编号
     * @return 与模型编号对应的目录项
     * @throws BusinessException 模型码为空或不在目录内时抛出 {@link ErrorCode#USER_LLM_CONFIG_INVALID}
     */
    public static ModelCode fromCode(String modelCode) {
        if (!StringUtils.hasText(modelCode)) {
            throw new BusinessException(ErrorCode.USER_LLM_CONFIG_INVALID);
        }
        String normalized = modelCode.trim();
        for (ModelCode value : values()) {
            if (value.code.equalsIgnoreCase(normalized)) {
                return value;
            }
        }
        throw new BusinessException(ErrorCode.USER_LLM_CONFIG_INVALID);
    }
}
