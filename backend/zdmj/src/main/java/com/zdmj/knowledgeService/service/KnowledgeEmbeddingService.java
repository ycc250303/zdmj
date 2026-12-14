package com.zdmj.knowledgeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentSource;
import com.zdmj.knowledgeService.dto.PreparedKnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import java.util.List;
import java.util.StringJoiner;

/** 知识文档向量化业务接口，负责用户文档处理及系统资料片段的完整替换和删除。 */
public interface KnowledgeEmbeddingService {

    /**
     * 在事务外抽文本并向量化，再以短事务覆盖保存向量和文档状态。
     * 开始时核对预期原文件，远程调用期间原文件变化时拒绝提交本次结果。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param documentId 知识文档编号
     * @param fileKey 本次预期处理的服务器文件标识
     * @return 本次事务实际提交的文档快照
     */
    KnowledgeDocument embed(CurrentActor actor, Long documentId, String fileKey);

    /**
     * 在事务外准备文档，正文摘要相同且现有版本可检索时复用片段。
     * @param previous 已核对归属的原文档，新增时为空
     * @param source 已验证并绑定正文读取方式的来源
     * @return 待发布的文档及片段
     */
    PreparedKnowledgeDocument prepare(KnowledgeDocument previous, KnowledgeDocumentSource source);

    /**
     * 在发布事务内替换已锁定或新增文档的向量，无返回值。
     * @param scope 业务入口固定的个人或系统范围
     * @param actor 个人文档的已认证操作者，仅系统导入为空
     * @param documentId 已核对归属的文档编号
     * @param previous 原片段数量，零表示无需删除
     * @param rows 按正文顺序生成的完整非空片段
     */
    void replace(KnowledgeScopeEnum scope, CurrentActor actor, Long documentId, int previous, List<KnowledgeVector> rows);

    /**
     * 在调用方事务内按文档范围删除片段，无返回值。
     * @param scope 业务入口固定的个人或系统范围
     * @param actor 个人文档的已认证操作者，仅系统导入为空
     * @param documentId 已核对归属的文档编号
     * @param expectedChunks 原片段数量，系统资料按发布前快照核对删除数量
     */
    void delete(KnowledgeScopeEnum scope, CurrentActor actor, Long documentId, int expectedChunks);

    /**
     * 将有限且非空的向量转换为 PostgreSQL 字面量，供入库与检索共用。
     *
     * @param vector 非空且各元素均为有限数值的向量
     * @return pgvector 格式的向量字面量
     * @throws IllegalArgumentException 向量为空或包含非有限数值
     */
    static String toVector(float[] vector) {
        if (vector == null || vector.length == 0) {
            throw new IllegalArgumentException("查询向量不能为空");
        }
        StringJoiner result = new StringJoiner(",", "[", "]");
        for (float value : vector) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("向量必须为有限数值");
            }
            result.add(Float.toString(value));
        }
        return result.toString();
    }
}
