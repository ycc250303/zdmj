package com.zdmj.knowledgeService.controller;

import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.multipart.MultipartFile;

import io.swagger.v3.oas.annotations.Parameter;
import com.zdmj.common.context.CurrentActor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.zdmj.common.model.CreateGroup;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.Result;
import com.zdmj.common.model.UpdateGroup;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentPublicResponse;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentRequest;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentResponse;
import com.zdmj.knowledgeService.service.KnowledgeDocumentService;

import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * 知识文档 HTTP 入口，负责参数校验、认证身份传递和调用文档服务。
 */
@RequiredArgsConstructor
@RestController
@RequestMapping("/knowledge-document")
@Tag(name = "知识库文档", description = "文档上传、检索与管理")
public class KnowledgeDocumentController {

    private final KnowledgeDocumentService knowledgeDocumentService;

    /**
     * 上传知识文档原文件并执行向量化。
     * 
     * @param actor   已认证操作者，包含用户编号
     * @param request 文档标题及业务元数据
     * @param file    上传的原文件
     * @return 保存和向量化完成后的文档信息
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<KnowledgeDocumentResponse> uploadKnowledgeDocument(@Parameter(hidden = true) CurrentActor actor,
            @Validated(CreateGroup.class) @ModelAttribute KnowledgeDocumentRequest request,
            @RequestParam("file") MultipartFile file) {
        return Result.success("知识文档保存并向量化成功", knowledgeDocumentService.create(actor, request, file));
    }

    /**
     * 更新知识文档，提交原文件时由业务服务执行替换及重新向量化。
     * 
     * @param actor   已认证操作者，包含用户编号
     * @param request 文档编号及待更新信息
     * @param file    可选的替换原文件；省略时保留原文件与向量
     * @return 知识文档
     */
    @PutMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<KnowledgeDocumentResponse> updateKnowledgeDocument(@Parameter(hidden = true) CurrentActor actor,
            @Validated(UpdateGroup.class) @ModelAttribute KnowledgeDocumentRequest request,
            @RequestParam(value = "file", required = false) MultipartFile file) {
        return Result.success("更新知识文档成功", knowledgeDocumentService.update(actor, request, file));
    }

    /**
     * 分页查询当前用户的知识文档
     * 
     * @param actor 已认证操作者，包含用户编号
     * @param page  页码，从 1 开始，默认 1
     * @param limit 每页条数，默认 20，最大 100
     * @return 当前用户的文档分页结果
     */
    @GetMapping
    public Result<PageDTO<KnowledgeDocumentPublicResponse>> listKnowledgeDocuments(
            @Parameter(hidden = true) CurrentActor actor,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer limit) {
        return Result.success("查询知识文档列表成功", knowledgeDocumentService.getByPage(actor, page, limit));
    }

    /**
     * 根据ID查询知识文档
     * 
     * @param actor 已认证操作者，包含用户编号
     * @param id    知识文档ID
     * @return 知识文档
     */
    @GetMapping("/{id}")
    public Result<KnowledgeDocumentPublicResponse> getKnowledgeDocumentById(
            @Parameter(hidden = true) CurrentActor actor, @PathVariable Long id) {
        return Result.success("查询知识文档成功", knowledgeDocumentService.getPublicById(actor, id));
    }

    /**
     * 删除知识文档
     * 
     * @param actor 已认证操作者，包含用户编号
     * @param id    知识文档ID
     * @return 删除成功响应
     */
    @DeleteMapping("/{id}")
    public Result<Void> deleteKnowledgeDocument(@Parameter(hidden = true) CurrentActor actor, @PathVariable Long id) {
        knowledgeDocumentService.delete(actor, id);
        return Result.success("删除知识文档成功", null);
    }

    /**
     * 下载当前用户的知识文档原文件。
     * 
     * @param actor 已认证操作者
     * @param id    文档编号
     * @return 文档服务生成的附件响应
     */
    @GetMapping("/{id}/download")
    public ResponseEntity<Resource> download(@Parameter(hidden = true) CurrentActor actor, @PathVariable Long id) {
        return knowledgeDocumentService.openDownload(actor, id);
    }

    /**
     * 同步重新执行向量化，原文件可用时允许显式重试。
     * 
     * @param actor 已认证操作者
     * @param id    文档编号
     * @return 重新处理后的文档信息
     */
    @PostMapping("/{id}/embedding")
    public Result<KnowledgeDocumentResponse> retry(@Parameter(hidden = true) CurrentActor actor,
            @PathVariable Long id) {
        return Result.success("文档向量化成功", knowledgeDocumentService.retryEmbedding(actor, id));
    }
}
