package com.zdmj.knowledgeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.model.PageDTO;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentResponse;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentRequest;
import com.zdmj.knowledgeService.enums.KnowledgeEmbeddingStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeFileStatusEnum;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;

/** 知识文档业务接口，负责文档生命周期、资源归属和原文件下载。 */
public interface KnowledgeDocumentService {

    /** 查询本人私有文档的公开信息。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @return 隐藏内部文件信息的文档响应
     */
    KnowledgeDocumentResponse get(CurrentActor actor, Long id);

    /** 分页查询当前用户的文档，按创建时间及编号倒序排列。
     * @param actor 已认证操作者
     * @param page 页码，可省略
     * @param limit 每页数量，可省略
     * @return 文档分页结果
     */
    PageDTO<KnowledgeDocumentResponse> page(CurrentActor actor, Integer page, Integer limit);

    /** 更新文档标题及业务元数据，提供原文件时保存待替换版本并继续提供原件。
     * @param actor 已认证操作者
     * @param request 文档编号及待更新信息
     * @param file 可选的替换原文件；省略时保留文件和向量状态
     * @return 更新后的文档信息
     */
    KnowledgeDocumentResponse update(CurrentActor actor, KnowledgeDocumentRequest request, MultipartFile file);

    /** 清理原文件后在同一事务中删除文档与向量，无返回值。
     * @param actor 已认证操作者
     * @param id 文档编号
     */
    void delete(CurrentActor actor, Long id);

    /** 保存原文件和摘要，向量化由独立请求触发。
     * @param actor 已认证操作者
     * @param request 文档标题及业务元数据
     * @param file 待保存的原文件
     * @return 保存后的待处理文档
     */
    KnowledgeDocumentResponse create(CurrentActor actor, KnowledgeDocumentRequest request,
            MultipartFile file);

    /** 校验文档归属及原文件状态，生成保留中文附件名称的下载响应。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @return 附件响应，输入流由 HTTP 响应转换器关闭
     */
    ResponseEntity<Resource> download(CurrentActor actor, Long id);

    /** 同步生成向量、发布替换文件或恢复失败操作，有效原向量继续复用。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @return 重新处理后的文档信息
     */
    KnowledgeDocumentResponse retry(CurrentActor actor, Long id);

    /**
     * 判断当前版本的知识文档是否可供检索。
     *
     * @param fileStatus 原文件状态码，对应 knowledge_documents.file_status
     * @param embeddingStatus 向量化状态码，对应 knowledge_documents.embedding_status
     * @return 原文件可用且向量化成功时为真
     */
    static boolean isSearchable(int fileStatus, int embeddingStatus) {
        return fileStatus == KnowledgeFileStatusEnum.READY.code()
                && embeddingStatus == KnowledgeEmbeddingStatusEnum.SUCCESS.getCode();
    }
}
