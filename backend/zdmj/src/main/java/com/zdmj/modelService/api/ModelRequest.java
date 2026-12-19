package com.zdmj.modelService.api;

import java.util.Objects;

/**
 * 单次文本或结构化生成使用的模型输入。
 *
 * @param message 待填入业务模板的输入
 * @param prompt 非空的提示词名称及变量配置
 */
public record ModelRequest(String message, PromptSpec prompt) {

    /** 校验单次模型请求的提示词配置。 */
    public ModelRequest {
        Objects.requireNonNull(prompt, "提示词配置不能为空");
    }
}
