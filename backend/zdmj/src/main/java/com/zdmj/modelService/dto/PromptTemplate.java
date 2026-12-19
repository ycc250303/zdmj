package com.zdmj.modelService.dto;

/**
 * 保存同一版本的提示词正文，缓存只保存未渲染的模板。
 * @param name Langfuse 完整名称
 * @param version 实际加载的正整数版本号
 * @param system 系统消息正文
 * @param userMessage Chat 模板的用户消息正文，Text 模板为空
 */
public record PromptTemplate(String name, int version, String system, String userMessage) {
}
