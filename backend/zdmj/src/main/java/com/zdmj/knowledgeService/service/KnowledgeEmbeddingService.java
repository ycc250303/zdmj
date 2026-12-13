package com.zdmj.knowledgeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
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
     * 提取本人文件正文并生成向量，文档归属与处理资格由调用方通过条件更新确认。
     * @param actor 已认证操作者
     * @param fileKey 已登记的个人文件标识
     * @return 待发布的向量片段
     */
    List<KnowledgeVector> generateUser(CurrentActor actor, String fileKey);

    /**
     * 在文档发布事务内保存个人文档向量，无返回值。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param previous 原有片段数量，零表示无需删除旧片段
     * @param rows 已生成的完整片段
     */
    void writeUser(Long id, Long userId, int previous, List<KnowledgeVector> rows);

    /**
     * 为系统资料生成待发布的向量片段。
     * @param text 系统资料正文
     * @return 按正文顺序排列的向量片段
     */
    List<KnowledgeVector> generateSystem(String text);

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

    /**
     * 在调用方事务内完整替换系统文档片段，无返回值。
     *
     * @param documentId 已锁定或本事务新增的系统文档编号
     * @param expectedChunks 比较阶段读取的旧片段数量，零表示没有旧片段
     * @param rows 已生成向量且按正文顺序排列的非空片段
     * @throws IllegalArgumentException 待写入片段为空
     * @throws IllegalStateException 删除或写入数量异常，由调用方事务回滚
     */
    void replaceSystem(Long documentId, int expectedChunks, List<KnowledgeVector> rows);

    /**
     * 在调用方事务内删除已锁定系统文档的旧片段，无返回值。
     *
     * @param documentId 已锁定的系统文档编号
     * @param expectedChunks 比较阶段读取的预期旧片段数量
     * @throws IllegalStateException 删除数量与预期不一致，由调用方事务回滚
     */
    void deleteSystem(Long documentId, int expectedChunks);

}
