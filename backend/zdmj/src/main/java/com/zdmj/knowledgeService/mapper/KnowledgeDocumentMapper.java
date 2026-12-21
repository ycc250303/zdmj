package com.zdmj.knowledgeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zdmj.knowledgeService.api.KnowledgeReference;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 读写知识文档，按归属、文件标识及处理状态限定个人文档的变更范围。 */
@Mapper
public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocument> {

    /**
     * 按文档编号升序读取本人可检索的文档标题。
     * @param userId 认证用户编号
     * @param ids 个人文档范围，null 为全部，空集合为关闭
     * @return 符合范围和发布状态的标题列表
     */
    List<String> listSearchablePersonalTitles(@Param("userId") Long userId, @Param("ids") List<Long> ids);

    /**
     * 查询授权范围内有可用文档的资料库，供检索前筛选。
     * @param userId 认证用户编号
     * @param ids 私有文档范围，null 为全部，空集合关闭私有检索
     * @param shared 允许检索的公共范围码值，关闭时为空
     * @return 存在可用资料的范围码值
     */
    List<Integer> availableScopes(@Param("userId") Long userId, @Param("ids") List<Long> ids,
            @Param("shared") Integer shared);

    /**
     * 读取本人私有文档。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @return 本人文档，不可见时为空
     */
    KnowledgeDocument findOwned(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * 按创建时间和编号倒序查询本人文档。
     * @param page 分页参数
     * @param userId 认证用户编号
     * @return 本人文档分页结果
     */
    Page<KnowledgeDocument> pageOwned(@Param("page") Page<KnowledgeDocument> page,
            @Param("userId") Long userId);

    /**
     * 登记首次上传的文档。
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param title 文档标题
     * @param metadata 待写入的元数据
     * @param now 应用当前时间
     * @return 数据库生成的文档编号
     */
    Long insertDocument(@Param("userId") Long userId, @Param("fileKey") String fileKey,
            @Param("title") String title, @Param("metadata") Map<String, Object> metadata,
            @Param("now") LocalDateTime now);

    /**
     * 确认首次写入的原文件和摘要。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param hash 原文件摘要
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument confirmFile(@Param("id") Long id, @Param("userId") Long userId, @Param("fileKey") String fileKey,
            @Param("hash") String hash, @Param("now") LocalDateTime now);

    /**
     * 只更新标题和业务属性。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 请求指定的文件标识，未限定时为空
     * @param title 文档标题
     * @param metadata 待写入的元数据
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument edit(@Param("id") Long id, @Param("userId") Long userId,
            @Param("fileKey") String fileKey, @Param("title") String title,
            @Param("metadata") Map<String, Object> metadata, @Param("now") LocalDateTime now);

    /**
     * 登记替换文件，保留当前文件及其属性。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param pendingKey 待替换文件标识
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument startReplace(@Param("id") Long id, @Param("userId") Long userId,
            @Param("pendingKey") String pendingKey, @Param("now") LocalDateTime now);

    /**
     * 切换到新文件并登记待清理的原文件。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param pendingKey 待替换文件标识
     * @param reuse 是否保留原向量及其完成时间
     * @param count 新向量片段数量
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument switchFile(@Param("id") Long id, @Param("userId") Long userId,
            @Param("fileKey") String fileKey, @Param("pendingKey") String pendingKey,
            @Param("count") int count, @Param("reuse") boolean reuse, @Param("now") LocalDateTime now);

    /**
     * 完成待替换文件保存，登记第二个请求所需的属性。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param pendingKey 待替换文件标识
     * @param metadata 新文件属性、摘要与标题
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument stageFile(@Param("id") Long id, @Param("userId") Long userId, @Param("fileKey") String fileKey,
            @Param("pendingKey") String pendingKey, @Param("metadata") Map<String, Object> metadata,
            @Param("now") LocalDateTime now);

    /**
     * 取得已保存的待替换任务，拒绝重复处理。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param pendingKey 待替换文件标识
     * @param now 应用当前时间
     * @return 本次处理快照，未取得处理资格时为空
     */
    KnowledgeDocument startPending(@Param("id") Long id, @Param("userId") Long userId,
            @Param("pendingKey") String pendingKey, @Param("now") LocalDateTime now);

    /**
     * 仅登记本次文件写入失败。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param pendingKey 待替换文件标识，首次写入时为空
     * @param now 应用当前时间
     * @return 实际影响的记录数
     */
    int failFile(@Param("id") Long id, @Param("userId") Long userId, @Param("fileKey") String fileKey,
            @Param("pendingKey") String pendingKey, @Param("now") LocalDateTime now);

    /**
     * 恢复替换前的文件并清除待处理属性。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param pendingKey 待替换文件标识
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument restoreFile(@Param("id") Long id, @Param("userId") Long userId, @Param("fileKey") String fileKey,
            @Param("pendingKey") String pendingKey, @Param("now") LocalDateTime now);

    /**
     * 清除与本次删除匹配的旧文件标识。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param retired 旧文件标识
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument clearRetired(@Param("id") Long id, @Param("userId") Long userId, @Param("fileKey") String fileKey,
            @Param("retired") String retired, @Param("now") LocalDateTime now);

    /**
     * 登记或继续删除，返回待清理文件信息。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument startDelete(@Param("id") Long id, @Param("userId") Long userId,
            @Param("now") LocalDateTime now);

    /**
     * 删除已完成文件清理的文档。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @return 实际影响的记录数
     */
    int deleteOwned(@Param("id") Long id, @Param("userId") Long userId, @Param("fileKey") String fileKey);

    /**
     * 登记本次向量处理，拒绝重复处理或文件变化。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param now 应用当前时间
     * @return 本次处理的编号、文件标识和原片段数，条件不匹配时为空
     */
    KnowledgeDocument startEmbedding(@Param("id") Long id, @Param("userId") Long userId, @Param("fileKey") String fileKey,
            @Param("now") LocalDateTime now);

    /**
     * 在保存事务内锁定当前正在处理的文件，防止过期向量提交。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 预期文件标识
     * @return 当前处理文档，不匹配时为空
     */
    KnowledgeDocument lockEmbedding(@Param("id") Long id, @Param("userId") Long userId,
            @Param("fileKey") String fileKey);

    /**
     * 在向量全部写入后记录片段数量、成功状态和完成时间。
     * @param count 实际保存的片段数量
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param now 应用当前时间
     * @return 更新后的文档，条件不匹配时为空
     */
    KnowledgeDocument finishEmbedding(@Param("id") Long id, @Param("userId") Long userId,
            @Param("fileKey") String fileKey, @Param("count") int count, @Param("now") LocalDateTime now);

    /**
     * 仅对仍在处理的同一文件登记失败。
     * @param id 文档编号
     * @param userId 认证用户编号
     * @param fileKey 当前原文件标识
     * @param message 错误说明
     * @param now 应用当前时间
     * @return 实际影响的记录数
     */
    int failEmbedding(@Param("id") Long id, @Param("userId") Long userId, @Param("fileKey") String fileKey,
            @Param("message") String message, @Param("now") LocalDateTime now);

    /**
     * 将中断的个人文档写入和向量处理分别标记为失败。
     * @param message 错误说明
     * @param now 应用当前时间
     * @return 实际影响的记录数
     */
    int recover(@Param("message") String message, @Param("now") LocalDateTime now);

    /**
     * 按报告可读范围查询本人文档及系统学习路线。
     * @param userId 认证用户编号
     * @param documentIds 引用的文档编号
     * @return 可见的文档来源
     */
    List<KnowledgeReference> selectReportReferences(@Param("userId") Long userId,
            @Param("documentIds") List<Long> documentIds);
}
