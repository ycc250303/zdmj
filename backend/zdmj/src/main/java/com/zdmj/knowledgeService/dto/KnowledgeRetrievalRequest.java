package com.zdmj.knowledgeService.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 知识库排序检索请求。
 *
 * @param query 非空白原始问题，最多 4000 个 UTF-16 代码单元
 * @param ragDocumentIds Long 范围内的正整数数组；null 表示全部用户文档，空列表关闭用户检索，保留顺序及重复值
 * @param useSystemKnowledge 系统知识库开关，JSON 缺省或 null 时为 false
 */
public record KnowledgeRetrievalRequest(
        @NotBlank(message = "查询内容不能为空")
        @Size(max = 4000, message = "查询长度不能超过4000个字符") String query,
        List<
                @NotNull(message = "ragDocumentIds 不能包含空值")
                @Positive(message = "ragDocumentIds 必须为正整数") Long> ragDocumentIds,
        Boolean useSystemKnowledge) {

    /**
     * 统一缺省检索开关并固定文档编号列表。
     *
     * @param query 非空白原始问题，最多 4000 个 UTF-16 代码单元
     * @param ragDocumentIds 个人文档正整数编号，允许为空
     * @param useSystemKnowledge 是否检索系统知识库
     */
    public KnowledgeRetrievalRequest {
        useSystemKnowledge = Boolean.TRUE.equals(useSystemKnowledge);
        if (ragDocumentIds != null) {
            ragDocumentIds = Collections.unmodifiableList(new ArrayList<>(ragDocumentIds));
        }
    }
}
