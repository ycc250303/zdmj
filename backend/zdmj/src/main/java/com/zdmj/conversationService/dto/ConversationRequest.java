package com.zdmj.conversationService.dto;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 创建会话请求。检索范围只接受 useSystemKnowledge、ragDocumentIds，其余键在保存时丢弃。
 *
 * @param config 对话配置，创建后、发出首条消息前可改；开关仅接受布尔值，文档编号仅接受 Long 范围内的正整数数组
 */
public record ConversationRequest(
        Map<String, Object> config) {

    /**
     * 保存创建会话时提交的配置快照。
     *
     * @param config 原始配置，允许省略或包含空值
     */
    public ConversationRequest {
        config = config == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(config));
    }
}
