package com.zdmj.conversationService.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 会话检索范围，对应 conversations.use_system_knowledge 和 rag_document_ids，发出首条消息后冻结。
 *
 * @param useSystemKnowledge 是否检索系统知识库，必填
 * @param ragDocumentIds 个人文档正整数编号，null 表示全部，空列表表示关闭，保留顺序及重复值
 */
public record ConversationConfig(
        @JsonProperty(required = true) @NotNull(message = "系统知识库开关不能为空") Boolean useSystemKnowledge,
        @JsonProperty(required = true) @JsonInclude(JsonInclude.Include.ALWAYS) List<
                @NotNull(message = "ragDocumentIds 不能包含空值")
                @Positive(message = "ragDocumentIds 必须为正整数") Long> ragDocumentIds) {

    /**
     * 创建不可变的检索配置。
     *
     * @param useSystemKnowledge 系统知识库开关
     * @param ragDocumentIds 个人文档范围，允许为 null
     */
    public ConversationConfig {
        if (ragDocumentIds != null) {
            ragDocumentIds = Collections.unmodifiableList(new ArrayList<>(ragDocumentIds));
        }
    }
}
