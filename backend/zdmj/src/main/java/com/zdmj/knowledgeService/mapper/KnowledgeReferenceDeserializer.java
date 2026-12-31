package com.zdmj.knowledgeService.mapper;

import com.zdmj.knowledgeService.dto.KnowledgeReference;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;

/** 读取报告中保存的知识引用，仅接受公开字段，忽略历史元数据和下载路径。 */
public final class KnowledgeReferenceDeserializer extends ValueDeserializer<KnowledgeReference> {

    /**
     * 校验历史快照的原始字段类型，保留缺省的分块编号和得分。
     *
     * @param parser 快照解析器
     * @param context 当前反序列化上下文
     * @return 不含下载路径的知识引用
     */
    @Override
    public KnowledgeReference deserialize(JsonParser parser, DeserializationContext context) {
        JsonNode node = context.readTree(parser);
        JsonNode id = node.get("documentId");
        JsonNode chunk = node.get("chunkIndex");
        JsonNode score = node.get("score");
        if (id == null || !id.isIntegralNumber() || !id.canConvertToLong()
                || (node.hasNonNull("chunkIndex") && (!chunk.isIntegralNumber() || !chunk.canConvertToInt()))
                || (node.hasNonNull("score") && !score.isNumber())) {
            return context.reportInputMismatch(KnowledgeReference.class, "知识引用编号、分块或得分类型非法");
        }
        for (String field : new String[] {"title", "snippet", "docCategory"}) {
            if (node.hasNonNull(field) && !node.get(field).isString()) {
                return context.reportInputMismatch(KnowledgeReference.class, "知识引用字段 %s 必须是文本", field);
            }
        }
        try {
            return new KnowledgeReference(id.longValue(), node.hasNonNull("chunkIndex") ? chunk.intValue() : null,
                    node.hasNonNull("score") ? score.doubleValue() : null, node.path("title").stringValue(null),
                    node.path("snippet").stringValue(null), node.path("docCategory").stringValue(null), null);
        } catch (IllegalArgumentException exception) {
            throw context.instantiationException(KnowledgeReference.class, exception);
        }
    }
}
