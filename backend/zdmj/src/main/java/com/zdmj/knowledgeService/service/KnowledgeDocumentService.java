package com.zdmj.knowledgeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.model.PageDTO;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentPublicResponse;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentRequest;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentResponse;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;

/** 知识文档业务接口，负责文档生命周期、资源归属和原文件下载。 */
public interface KnowledgeDocumentService {

    /** 读取当前用户的文档并校验归属。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @return 本人文档实体
     */
    KnowledgeDocument getById(CurrentActor actor, Long id);

    /** 查询当前用户可见的文档信息。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @return 隐藏内部文件信息的文档响应
     */
    KnowledgeDocumentPublicResponse getPublicById(CurrentActor actor, Long id);

    /** 分页查询当前用户的文档，按创建时间及编号倒序排列。
     * @param actor 已认证操作者
     * @param page 页码，可省略
     * @param limit 每页数量，可省略
     * @return 文档分页结果
     */
    PageDTO<KnowledgeDocumentPublicResponse> getByPage(CurrentActor actor, Integer page, Integer limit);

    /** 更新文档标题及业务元数据，提供原文件时替换文件并重新向量化。
     * @param actor 已认证操作者
     * @param request 文档编号及待更新信息
     * @param file 可选的替换原文件；省略时保留文件和向量状态
     * @return 更新后的文档信息
     */
    KnowledgeDocumentResponse update(CurrentActor actor, KnowledgeDocumentRequest request, MultipartFile file);

    /** 删除文档原文件及关联向量，通过短事务控制删除状态。
     * @param actor 已认证操作者
     * @param id 文档编号
     */
    void delete(CurrentActor actor, Long id);

    /** 上传知识文档并执行向量化，保留已登记文档的处理失败信息。
     * @param actor 已认证操作者
     * @param request 文档标题及业务元数据
     * @param file 待保存的原文件
     * @return 完成保存和向量化的文档信息
     */
    KnowledgeDocumentResponse create(CurrentActor actor, KnowledgeDocumentRequest request,
            MultipartFile file);

    /** 校验文档归属及原文件状态，生成保留中文附件名称的下载响应。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @return 附件响应，输入流由 HTTP 响应转换器关闭
     */
    ResponseEntity<Resource> openDownload(CurrentActor actor, Long id);

    /** 恢复失败替换或清理旧文件后，重新执行文档向量化。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @return 重新处理后的文档信息
     */
    KnowledgeDocumentResponse retryEmbedding(CurrentActor actor, Long id);

}
