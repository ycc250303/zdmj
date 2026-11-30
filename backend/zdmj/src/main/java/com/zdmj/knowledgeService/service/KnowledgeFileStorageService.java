package com.zdmj.knowledgeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.knowledgeService.dto.StoredFile;
import java.io.InputStream;
import org.springframework.web.multipart.MultipartFile;

/** 知识模块内部的原文件存储，负责用户目录、文件格式和持久化规则。 */
public interface KnowledgeFileStorageService {

    /**
     * 校验上传文件并生成待登记的相对标识，此时尚未写入磁盘。
     * @param actor 已认证操作者
     * @param file 上传的 PDF 或 Markdown，必须非空且不超过大小上限
     * @return 用于登记及写入校验的可信文件描述
     * @throws BusinessException 文件大小、类型或名称不符合要求
     */
    StoredFile prepare(CurrentActor actor, MultipartFile file);

    /**
     * 写入临时文件、校验内容并原子移动为正式文件。
     * @param actor 已认证操作者
     * @param target 已登记的文件描述
     * @param file 上传原文件
     * @return 原文件内容的 SHA-256
     * @throws BusinessException 输入读取失败、内容非法或存储不可用
     */
    String save(CurrentActor actor, StoredFile target, MultipartFile file);

    /**
     * 校验相对标识和用户归属后打开文件，调用方负责关闭输入流。
     * @param actor 已认证操作者
     * @param key 当前用户目录内的文件标识
     * @return 原文件输入流
     * @throws BusinessException 标识非法、归属不符或存储不可用
     */
    InputStream openInputStream(CurrentActor actor, String key);

    /**
     * 校验归属后删除原文件和未完成的临时文件，文件缺失时视为清理完成。
     * @param actor 已认证操作者
     * @param key 当前用户目录内的文件标识
     * @throws BusinessException 标识非法、归属不符或存储不可用
     */
    void delete(CurrentActor actor, String key);
}
