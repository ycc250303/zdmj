package com.zdmj.knowledgeService.dto;

import com.zdmj.knowledgeService.mapper.KnowledgeRetrievalRequestDeserializer;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 知识库排序检索请求。
 *
 * @param query 非空白原始问题，最多 4000 个 UTF-16 代码单元
 * @param ragDocumentIds Long 范围内的正整数数组；null 表示全部用户文档，空列表关闭用户检索，保留顺序及重复值
 * @param useSystemKnowledge 系统知识库开关，JSON 缺省或 null 时为 false
 */
@JsonDeserialize(using = KnowledgeRetrievalRequestDeserializer.class)
public record KnowledgeRetrievalRequest(
        @NotBlank(message = "查询内容不能为空")
        @Size(max = 4000, message = "查询长度不能超过4000个字符") String query,
        List<Long> ragDocumentIds,
        boolean useSystemKnowledge) {

    /**
     * 创建通过基本校验的检索请求，固定文档编号列表。
     *
     * @param query 非空白原始问题，最多 4000 个 UTF-16 代码单元
     * @param ragDocumentIds 个人文档正整数编号，允许为空
     * @param useSystemKnowledge 是否检索系统知识库
     */
    public KnowledgeRetrievalRequest {
        if (query == null || query.isBlank() || query.length() > 4000) {
            throw new IllegalArgumentException("query 必须为非空白字符串，长度不能超过4000个字符");
        }
        if (ragDocumentIds != null) {
            for (int index = 0; index < ragDocumentIds.size(); index++) {
                Long id = ragDocumentIds.get(index);
                if (id == null || id <= 0) {
                    throw new IllegalArgumentException("ragDocumentIds[" + index + "] 必须为正整数");
                }
            }
            ragDocumentIds = List.copyOf(ragDocumentIds);
        }
    }
}
