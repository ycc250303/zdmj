package com.zdmj.knowledgeService.mapper;

import com.zdmj.knowledgeService.dto.KnowledgeRetrievalRequest;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;

/** 按检索接口的原始 JSON 类型读取问题、个人文档范围及系统知识开关。 */
public final class KnowledgeRetrievalRequestDeserializer extends ValueDeserializer<KnowledgeRetrievalRequest> {

    /**
     * 读取检索请求，拒绝字符串、浮点数和布尔值之间的隐式转换。
     *
     * @param parser 请求正文解析器
     * @param context 当前反序列化上下文
     * @return 校验完成的检索请求
     */
    @Override
    public KnowledgeRetrievalRequest deserialize(JsonParser parser, DeserializationContext context) {
        JsonNode node = context.readTree(parser);
        JsonNode query = node.get("query");
        JsonNode flag = node.get("useSystemKnowledge");
        JsonNode ids = node.get("ragDocumentIds");
        if (query == null || !query.isString()) {
            return context.reportInputMismatch(KnowledgeRetrievalRequest.class, "query 必须为字符串");
        }
        if (node.hasNonNull("useSystemKnowledge") && !flag.isBoolean()) {
            return context.reportInputMismatch(KnowledgeRetrievalRequest.class, "useSystemKnowledge 必须为布尔值");
        }
        List<Long> documentIds = null;
        if (node.hasNonNull("ragDocumentIds")) {
            if (!ids.isArray()) {
                return context.reportInputMismatch(KnowledgeRetrievalRequest.class, "ragDocumentIds 必须为数组或 null");
            }
            documentIds = new ArrayList<>(ids.size());
            for (JsonNode id : ids) {
                if (!id.isIntegralNumber() || !id.canConvertToLong()) {
                    return context.reportInputMismatch(KnowledgeRetrievalRequest.class,
                            "ragDocumentIds[%d] 必须为 Long 范围内的正整数", documentIds.size());
                }
                documentIds.add(id.longValue());
            }
        }
        try {
            return new KnowledgeRetrievalRequest(query.stringValue(), documentIds,
                    node.hasNonNull("useSystemKnowledge") && flag.booleanValue());
        } catch (IllegalArgumentException exception) {
            throw context.instantiationException(KnowledgeRetrievalRequest.class, exception);
        }
    }
}
