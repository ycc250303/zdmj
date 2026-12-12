package com.zdmj.knowledgeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import java.util.List;

/** 知识文档向量化业务接口，负责用户文档处理及系统资料片段的完整替换和删除。 */
public interface KnowledgeEmbeddingService {

    /**
     * 在事务外抽文本并向量化，再以短事务覆盖保存向量和文档状态。
     * 远程调用期间来源地址变化时，不写入这次算出的向量。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param knowledgeDocumentId 知识文档编号
     */
    void vectorizeAndStore(CurrentActor actor, Long knowledgeDocumentId);

    /**
     * 在调用方事务内完整替换系统文档片段，无返回值。
     *
     * @param documentId 已锁定或本事务新增的系统文档编号
     * @param expectedChunks 比较阶段读取的旧片段数量，零表示没有旧片段
     * @param sourceUrl 已校验的原文地址，用于设置检索来源
     * @param rows 已生成向量且按正文顺序排列的非空片段
     * @throws IllegalArgumentException 待写入片段为空
     * @throws IllegalStateException 删除或写入数量异常，由调用方事务回滚
     */
    void replaceSystem(Long documentId, int expectedChunks, String sourceUrl, List<KnowledgeVector> rows);

    /**
     * 在调用方事务内删除已锁定系统文档的旧片段，无返回值。
     *
     * @param documentId 已锁定的系统文档编号
     * @param expectedChunks 比较阶段读取的预期旧片段数量
     * @throws IllegalStateException 删除数量与预期不一致，由调用方事务回滚
     */
    void deleteSystem(Long documentId, int expectedChunks);

}
