package com.zdmj.knowledgeService.service;

import com.zdmj.knowledgeService.dto.KnowledgeHit;
import com.zdmj.knowledgeService.dto.KnowledgeReference;
import com.zdmj.knowledgeService.dto.KnowledgeRetrievalResponse;

import com.zdmj.common.context.CurrentActor;
import java.util.List;

/**
 * 知识模块公开排序检索、对话资料整理及报告引用入口，统一资源范围和可返回字段。
 */
public interface KnowledgeRagService {

    /**
     * 提供本轮允许检索的个人文档标题，供模型判断资料相关性。
     * @param actor 已认证操作者
     * @param ragDocumentIds 个人文档范围，null 为全部，空集合为关闭
     * @return 按文档编号升序排列的只读标题列表
     */
    List<String> listSearchablePersonalTitles(CurrentActor actor, List<Long> ragDocumentIds);

    /**
     * 检索并排序本人及系统知识，统一提供查询改写、范围过滤和数量限制。
     * 对话资料整理与本方法共用排序逻辑，两类来源均关闭时返回无命中的检索结果。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param userMessage 用户查询文本
     * @param ragDocumentIds 私有文档范围，null 表示全部，空集合表示关闭私有检索
     * @param useSystemKnowledge 是否检索系统知识库
     * @return 包含查询信息及排序后命中的检索结果
     */
    KnowledgeRetrievalResponse retrieveRanked(CurrentActor actor, String userMessage, List<Long> ragDocumentIds,
            boolean useSystemKnowledge);

    /**
     * 检索本人私有库和学习路线库，合并后保留最多八条并应用分类偏好。
     * @param actor 已认证操作者
     * @param query 报告构造的非空检索文本
     * @return 已授权命中，无命中时为空集合；远程与数据库异常立即传播
     */
    List<KnowledgeHit> retrieveLearningPaths(CurrentActor actor, String query);

    /**
     * 批量校验报告来源，保留生成片段和得分并重新生成可返回的引用。
     * @param actor 已认证操作者
     * @param snapshots 非空引用组成的历史快照集合，允许空集合
     * @return 按原顺序返回可见引用；非法快照和数据库异常立即传播
     */
    List<KnowledgeReference> resolveReportReferences(CurrentActor actor, List<KnowledgeReference> snapshots);

    /**
     * 按授权范围检索知识，按原文顺序拼接片段并限制上下文长度。
     *
     * @param actor 已认证操作者
     * @param conversationId 用于关联检索日志的会话编号
     * @param userMessage 当前用户问题
     * @param ragDocumentIds 个人文档范围，null 表示全部，空列表表示关闭
     * @param useSystemKnowledge 是否检索系统知识库
     * @return 可供回答使用的资料正文，无可用正文时返回空字符串
     */
    String retrieveContext(CurrentActor actor, Long conversationId, String userMessage,
            List<Long> ragDocumentIds, boolean useSystemKnowledge);

    /**
     * 直接用 Agent 给出的检索词查询授权资料，跳过模型改写，沿用对话正文长度限制。
     *
     * @param actor 已认证操作者
     * @param conversationId 用于关联检索日志的会话编号
     * @param query Agent 生成的非空白检索词，最多 4000 个 UTF-16 代码单元
     * @param ragDocumentIds 会话授权的个人文档范围，null 表示本人全部文档，空列表表示关闭
     * @param useSystemKnowledge 会话是否允许检索系统知识库
     * @return 按原文顺序整理的资料正文，无可用正文时返回空字符串
     */
    String retrieveAgentContext(CurrentActor actor, Long conversationId, String query,
            List<Long> ragDocumentIds, boolean useSystemKnowledge);
}
