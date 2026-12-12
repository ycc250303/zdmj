package com.zdmj.knowledgeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.exception.ProblemDetailSupport;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.PageRequests;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentPublicResponse;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentRequest;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentResponse;
import com.zdmj.knowledgeService.dto.StoredFile;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.enums.KnowledgeEmbeddingStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeFileStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.KnowledgeDocumentService;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import com.zdmj.knowledgeService.service.KnowledgeFileStorageService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.multipart.MultipartFile;

/**
 * 知识文档生命周期服务，负责本人文档的查询、上传、更新、删除、下载及中断恢复。
 * 通过短事务管理文档状态与资源归属，在事务外读写原文件并执行向量化。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class KnowledgeDocumentServiceImpl implements KnowledgeDocumentService {

    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final KnowledgeEmbeddingService knowledgeEmbeddingService;
    private final KnowledgeFileStorageService fileStorageService;
    private final KnowledgeVectorMapper knowledgeVectorMapper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;


    /**
     * 上传本人私有知识文档，登记处理状态并完成原文件保存和向量化。
     *
     * @param actor 已认证操作者，用于确定文档归属
     * @param request 文档标题及用于分类的可选来源信息
     * @param file 待保存的 PDF 或 Markdown 原文件
     * @return 完成原文件保存及向量化的文档信息
     * @throws BusinessException 标题或上传文件不符合要求
     * @throws IllegalStateException 文档插入数量或生成的编号不符合预期
     * @throws ErrorResponseException 登记后的文件保存或向量化失败，响应携带文档编号
     */
    @Override
    public KnowledgeDocumentResponse create(CurrentActor actor, KnowledgeDocumentRequest request, MultipartFile file) {
        // 1.校验文档标题及上传文件，生成待登记的原文件描述。
        validateRequest(request);
        StoredFile target = fileStorageService.prepare(actor, file);
        // 2.准备本人私有文档，登记文件写入中和向量化等待状态。
        KnowledgeDocument document = new KnowledgeDocument();
        document.setUserId(actor.userId());
        document.setScope(KnowledgeScopeEnum.USER.getCode());
        document.setContent(target.key());
        document.setTitle(request.title().trim());
        document.setFileStatus(KnowledgeFileStatusEnum.WRITING.code());
        document.setEmbeddingStatus(KnowledgeEmbeddingStatusEnum.PENDING.getCode());
        document.setMetadata(fileMetadata(request, target));
        // 3.在短事务内登记文档，确认插入数量及数据库生成的编号。
        transactionTemplate.executeWithoutResult(status -> {
            if (knowledgeDocumentMapper.insert(document) != 1 || document.getId() == null) {
                throw new IllegalStateException("知识文档插入结果无效");
            }
        });
        // 4.在事务外保存原文件，确认文件状态后执行向量化。
        return saveAndEmbed(actor, document.getId(), target, file, false);
    }

    /**
     * 替换本人文档的原文件，登记待替换信息并重新执行向量化。
     *
     * @param actor 已认证操作者
     * @param request 待替换文档的编号、标题及可选来源信息
     * @param file 待替换的 PDF 或 Markdown 原文件
     * @return 完成替换及向量化的文档信息
     * @throws BusinessException 文档不可见、提交内容非法或当前状态不允许替换
     * @throws ErrorResponseException 登记后的文件保存或向量化失败，响应携带文档编号
     */
    private KnowledgeDocumentResponse replace(CurrentActor actor, KnowledgeDocumentRequest request,
            MultipartFile file) {
        // 1.校验替换请求及上传文件，生成新的原文件描述。
        validateRequest(request);
        StoredFile target = fileStorageService.prepare(actor, file);
        // 2.锁定本人文档，确认允许替换后登记待替换文件及标题。
        transactionTemplate.executeWithoutResult(status -> {
            KnowledgeDocument current = lockOwnedDocument(actor, request.id());
            requireReady(current);
            if (current.getMetadata().containsKey("retiredFile")
                    || Objects.equals(current.getEmbeddingStatus(), KnowledgeEmbeddingStatusEnum.RUNNING.getCode())) {
                throw conflict();
            }
            Map<String, Object> metadata = new LinkedHashMap<>(current.getMetadata());
            metadata.put("pendingFile", fileMetadata(request, target));
            metadata.put("pendingKey", target.key());
            metadata.put("pendingTitle", request.title().trim());
            changeFileState(actor, current.getId(), KnowledgeFileStatusEnum.READY, KnowledgeFileStatusEnum.WRITING,
                    metadata);
        });
        // 3.在事务外保存新原文件，确认替换结果后重新向量化。
        return saveAndEmbed(actor, request.id(), target, file, true);
    }

        /**
     * 更新本人文档的标题和业务元数据，提交原文件时执行替换并重新向量化。
     *
     * @param actor 已认证操作者
     * @param request 文档编号、标题及可选来源信息；不替换文件时来源标识必须保持一致
     * @param file 可选的替换原文件；省略时保留原文件及已有向量
     * @return 更新后的文档信息
     * @throws BusinessException 文档不可见、提交内容非法或当前状态不允许更新
     * @throws ErrorResponseException 替换原文件期间保存或向量化失败，响应携带文档编号
     */
        @Override
        public KnowledgeDocumentResponse update(CurrentActor actor, KnowledgeDocumentRequest request, MultipartFile file) {
            // 1.提交原文件时进入替换流程。
            if (file != null) {
                return replace(actor, request, file);
            }
            // 2.锁定本人文档，校验文件可用状态、来源标识和标题。
            return transactionTemplate.execute(status -> {
                KnowledgeDocument current = lockOwnedDocument(actor, request.id());
                requireReady(current);
                if (request.content() != null && !request.content().equals(downloadPath(current))
                        && !request.content().equals(current.getContent())) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR, "替换原文件请提交文件表单");
                }
                if (request.title() == null || request.title().isBlank() || request.title().length() > 500) {
                    throw new BusinessException(ErrorCode.VALIDATION_ERROR, "文档标题长度必须为 1 至 500 个字符");
                }
                // 3.保留原文件属性，仅更新标题和业务分类元数据。
                Map<String, Object> metadata = new LinkedHashMap<>(current.getMetadata());
                metadata.putAll(buildMetadata(request));
                updateDocument(ownedUpdate(actor, current.getId())
                        .eq(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.READY.code())
                        .set(KnowledgeDocument::getTitle, request.title().trim())
                        .set(KnowledgeDocument::getMetadata, metadata,
                                "typeHandler=com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler"));
                return toResponse(getById(actor, current.getId()));
            });
        }

    /**
     * 保存已登记的原文件并完成向量化，处理失败时保留可查询的文档编号及原始原因。
     *
     * @param actor 已认证操作者
     * @param id 已登记的本人文档编号
     * @param target 已完成上传校验并登记的目标文件描述
     * @param file 请求中的原文件
     * @param replacement 是否执行原文件替换；为 true 时核对待替换标识并保留旧文件清理信息
     * @return 完成文件确认及向量化的文档信息
     * @throws ErrorResponseException 文件保存、状态确认或向量化失败，响应携带文档编号
     */
    private KnowledgeDocumentResponse saveAndEmbed(CurrentActor actor, Long id, StoredFile target, MultipartFile file,
            boolean replacement) {
        boolean fileConfirmed = false;
        try {
            // 1.保存原文件并生成 SHA-256 摘要
            String hash = fileStorageService.save(actor, target, file);
            transactionTemplate.executeWithoutResult(status -> {
                // 2.锁定本人文档，核对写入状态及待替换文件标识。
                KnowledgeDocument current = lockOwnedDocument(actor, id);
                if (!Objects.equals(current.getFileStatus(), KnowledgeFileStatusEnum.WRITING.code())) {
                    throw conflict();
                }
                // 3.准备正式文件信息，替换场景保留旧文件标识供后续清理。
                Map<String, Object> metadata = replacement ? new LinkedHashMap<>() : current.getMetadata();
                String title = current.getTitle();
                if (replacement) {
                    if (!target.key().equals(current.getMetadata().get("pendingKey"))) {
                        throw conflict();
                    }
                    ((Map<?, ?>) current.getMetadata().get("pendingFile"))
                            .forEach((key, value) -> metadata.put(key.toString(), value));
                    metadata.put("retiredFile", current.getContent());
                    title = current.getMetadata().get("pendingTitle").toString();
                }
                // 4.确认正式文件状态并清除旧向量及上次处理结果。
                var update = ownedUpdate(actor, id)
                        .eq(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.WRITING.code())
                        .set(KnowledgeDocument::getContent, target.key()).set(KnowledgeDocument::getTitle, title)
                        .set(KnowledgeDocument::getContentHash, hash)
                        .set(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.READY.code())
                        .set(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.PENDING.getCode())
                        .set(KnowledgeDocument::getChunkCount, 0).set(KnowledgeDocument::getLastError, null)
                        .set(KnowledgeDocument::getLastEmbeddedAt, null)
                        .set(KnowledgeDocument::getMetadata, metadata,
                                "typeHandler=com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler");
                updateDocument(update);
                knowledgeVectorMapper.deleteByDocumentIdAndUserId(id, actor.userId());
            });
            // 5.文件确认成功后清理旧文件并执行向量化。
            fileConfirmed = true;
            return retryEmbedding(actor, id);
        } catch (RuntimeException failure) {
            // 6.文件确认失败时标记原文件失败，保留处理异常及可供查询的文档编号。
            if (!fileConfirmed) {
                try {
                    knowledgeDocumentMapper.update(null, ownedUpdate(actor, id)
                            .eq(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.WRITING.code())
                            .set(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.FAILED.code()));
                } catch (RuntimeException markingFailure) {
                    failure.addSuppressed(markingFailure);
                }
            }
            ErrorCode code = failure instanceof BusinessException business
                    ? business.getErrorCode()
                    : ErrorCode.SYSTEM_EXCEPTION;
            var problem = ProblemDetailSupport.of(code,
                    failure instanceof BusinessException ? failure.getMessage() : code.getMessage());
            problem.setProperty("documentId", id);
            log.error("知识文档处理失败: documentId={}", id, failure);
            throw new ErrorResponseException(code.getHttpStatus(), problem, failure);
        }
    }

    /**
     * 读取本人私有知识文档，统一校验文档存在性、使用范围和用户归属。
     *
     * @param actor 已认证操作者
     * @param id 待查询文档编号
     * @return 已完成归属校验的文档实体
     * @throws BusinessException 文档不存在或不属于当前用户的私有文档
     */
    @Override
    public KnowledgeDocument getById(CurrentActor actor, Long id) {
        KnowledgeDocument document = knowledgeDocumentMapper.selectById(id);
        if (document == null || !Objects.equals(document.getScope(), KnowledgeScopeEnum.USER.getCode())
                || !actor.userId().equals(document.getUserId())) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND);
        }
        return document;
    }

    /**
     * 查询本人文档的公开信息，隐藏内部文件标识及处理元数据。
     *
     * @param actor 已认证操作者
     * @param id 待查询文档编号
     * @return 包含下载地址和处理状态的文档公开响应
     * @throws BusinessException 文档不存在或不属于当前用户的私有文档
     */
    @Override
    public KnowledgeDocumentPublicResponse getPublicById(CurrentActor actor, Long id) {
        return toPublicResponse(getById(actor, id));
    }

    /**
     * 分页查询本人私有文档，按创建时间和编号倒序返回公开信息。
     *
     * @param actor 已认证操作者
     * @param page 页码，可省略；为空或小于 1 时按第 1 页查询
     * @param limit 每页数量，可省略；为空或小于 1 时取 20，最大取 100
     * @return 包含文档公开信息和总数量的分页结果
     */
    @Override
    public PageDTO<KnowledgeDocumentPublicResponse> getByPage(CurrentActor actor, Integer page, Integer limit) {
        Page<KnowledgeDocument> result = knowledgeDocumentMapper.selectPage(
                PageRequests.toPage(PageRequests.normalize(page, limit)),
                new LambdaQueryWrapper<KnowledgeDocument>()
                        .eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.USER.getCode())
                        .eq(KnowledgeDocument::getUserId, actor.userId())
                        .orderByDesc(KnowledgeDocument::getCreatedAt).orderByDesc(KnowledgeDocument::getId));
        return PageDTO.from(result, result.getRecords().stream().map(this::toPublicResponse).toList());
    }



    /**
     * 删除本人文档、关联向量及相关原文件，无返回值。
     * 文件清理失败时保留删除中状态，供后续重新执行删除。
     *
     * @param actor 已认证操作者
     * @param id 待删除文档编号
     * @throws BusinessException 文档不可见、正在写入、文件清理失败或删除时状态发生冲突
     */
    @Override
    public void delete(CurrentActor actor, Long id) {
        // 1.锁定本人文档，拒绝正在写入的文档并登记删除中状态。
        KnowledgeDocument document = transactionTemplate.execute(status -> {
            KnowledgeDocument current = lockOwnedDocument(actor, id);
            if (Objects.equals(current.getFileStatus(), KnowledgeFileStatusEnum.WRITING.code())) {
                throw conflict();
            }
            updateDocument(ownedUpdate(actor, id)
                    .set(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.DELETING.code()));
            return current;
        });
        // 2.在事务外清理正式文件、待替换文件及尚未清理的旧文件。
        fileStorageService.delete(actor, document.getContent());
        for (String field : List.of("pendingKey", "retiredFile")) {
            Object key = document.getMetadata().get(field);
            if (key != null) {
                fileStorageService.delete(actor, key.toString());
            }
        }
        // 3.在短事务内删除关联向量和文档，确认文档仍处于删除中状态。
        transactionTemplate.executeWithoutResult(status -> {
            knowledgeVectorMapper.deleteByDocumentIdAndUserId(id, actor.userId());
            if (knowledgeDocumentMapper.delete(new LambdaQueryWrapper<KnowledgeDocument>()
                    .eq(KnowledgeDocument::getId, id).eq(KnowledgeDocument::getUserId, actor.userId())
                    .eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.USER.getCode())
                    .eq(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.DELETING.code())) != 1) {
                throw conflict();
            }
        });
    }

    /**
     * 生成本人文档原文件的附件下载响应，保留中文文件名并限制客户端缓存。
     *
     * @param actor 已认证操作者
     * @param id 待下载文档编号
     * @return 包含文件类型、长度和附件名称的响应，输入流由 HTTP 响应转换器写出并关闭
     * @throws BusinessException 文档不可见、原文件不可用或文件无法读取
     * @throws NullPointerException 已登记的原文件元数据缺少必填项
     * @throws IllegalArgumentException 已登记的文件长度或内容类型无效
     */
    @Override
    public ResponseEntity<Resource> openDownload(CurrentActor actor, Long id) {
        // 1.校验资源归属和文件可用状态，读取原文件信息
        KnowledgeDocument document = getById(actor, id);
        requireReady(document);
        Map<String, Object> meta = document.getMetadata();
        String name = Objects.requireNonNull(meta.get("fileName"), "缺少原始文件名").toString();
        String type = Objects.requireNonNull(meta.get("contentType"), "缺少文件类型").toString();
        long size = ((Number) Objects.requireNonNull(meta.get("fileSize"), "缺少文件大小")).longValue();
        if (size <= 0) {
            throw new IllegalArgumentException("文件长度无效");
        }
        // 2.生成附件响应头后打开文件流，交由响应转换器写出并关闭
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(type))
                .contentLength(size)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(name, StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(new InputStreamResource(fileStorageService.openInputStream(actor, document.getContent())));
    }

    /**
     * 恢复失败替换或清理已替换的旧文件后，重新执行本人文档的向量化。
     *
     * @param actor 已认证操作者
     * @param id 待重新处理的文档编号
     * @return 完成恢复、文件清理及向量化后的文档信息
     * @throws BusinessException 文档不可见、状态发生冲突、原文件不可用或向量化失败
     */
    @Override
    public KnowledgeDocumentResponse retryEmbedding(CurrentActor actor, Long id) {
        // 1.失败替换仍保留原文件时，清理待替换文件并恢复原文件可用状态。
        KnowledgeDocument document = getById(actor, id);
        if (Objects.equals(document.getFileStatus(), KnowledgeFileStatusEnum.FAILED.code())
                && document.getMetadata().containsKey("pendingKey")) {
            String pending = document.getMetadata().get("pendingKey").toString();
            fileStorageService.delete(actor, pending);
            transactionTemplate.executeWithoutResult(status -> {
                KnowledgeDocument current = lockOwnedDocument(actor, id);
                if (!Objects.equals(current.getFileStatus(), KnowledgeFileStatusEnum.FAILED.code())
                        || !pending.equals(current.getMetadata().get("pendingKey"))) {
                    throw conflict();
                }
                Map<String, Object> metadata = new LinkedHashMap<>(current.getMetadata());
                List.of("pendingKey", "pendingFile", "pendingTitle").forEach(metadata::remove);
                changeFileState(actor, id, KnowledgeFileStatusEnum.FAILED, KnowledgeFileStatusEnum.READY, metadata);
            });
            document = getById(actor, id);
        }
        // 2.清理成功替换后遗留的旧文件，更新前再次核对当前原文件标识。
        requireReady(document);
        KnowledgeDocument snapshot = document;
        Object retired = document.getMetadata().get("retiredFile");
        if (retired != null) {
            fileStorageService.delete(actor, retired.toString());
            transactionTemplate.executeWithoutResult(status -> {
                KnowledgeDocument current = lockOwnedDocument(actor, id);
                requireReady(current);
                if (!snapshot.getContent().equals(current.getContent())) {
                    throw conflict();
                }
                Map<String, Object> metadata = new LinkedHashMap<>(current.getMetadata());
                metadata.remove("retiredFile");
                changeFileState(actor, id, KnowledgeFileStatusEnum.READY, KnowledgeFileStatusEnum.READY, metadata);
            });
        }
        // 3.对当前已确认的原文件执行向量化，并读取最新处理结果。
        knowledgeEmbeddingService.vectorizeAndStore(actor, id);
        return toResponse(getById(actor, id));
    }

    /**
     * 在单实例启动时恢复上次进程中断的私有文档处理状态，无参数、无返回值。
     * 将文件写入中和向量化进行中状态分别标记为失败，保留文档供用户重新处理。
     */
    @EventListener(ApplicationStartedEvent.class)
    public void recoverInterruptedOperations() {
        transactionTemplate.executeWithoutResult(status -> {
            // 1.将上次进程中断的私有文件写入标记为失败。
            knowledgeDocumentMapper.update(null, new LambdaUpdateWrapper<KnowledgeDocument>()
                    .eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.USER.getCode())
                    .eq(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.WRITING.code())
                    .set(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.FAILED.code())
                    .set(KnowledgeDocument::getUpdatedAt, LocalDateTime.now(clock)));
            // 2.将尚未结束的私有文档向量化标记为失败，并提示用户重新处理。
            knowledgeDocumentMapper.update(null, new LambdaUpdateWrapper<KnowledgeDocument>()
                    .eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.USER.getCode())
                    .eq(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.RUNNING.getCode())
                    .set(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.FAILED.getCode())
                    .set(KnowledgeDocument::getLastError, "处理被中断，请重新处理文档")
                    .set(KnowledgeDocument::getUpdatedAt, LocalDateTime.now(clock)));
        });
    }

    /**
     * 在当前事务中锁定本人私有文档，供后续状态校验和写入使用。
     *
     * @param actor 已认证操作者
     * @param id 待锁定的文档编号
     * @return 已取得行锁的本人私有文档
     * @throws BusinessException 文档不存在或不属于当前用户的私有文档
     */
    private KnowledgeDocument lockOwnedDocument(CurrentActor actor, Long id) {
        KnowledgeDocument document = knowledgeDocumentMapper.selectOwnedForUpdate(id, actor.userId());
        if (document == null) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND);
        }
        return document;
    }

    /**
     * 按预期原文件状态更新本人文档的状态和元数据，无返回值。
     *
     * @param actor 已认证操作者
     * @param id 待更新文档编号
     * @param expected 更新前必须满足的原文件状态
     * @param next 更新后的目标原文件状态
     * @param metadata 本次完整保存的文档元数据
     * @throws BusinessException 更新数量不为一，文档归属或预期状态发生冲突
     */
    private void changeFileState(CurrentActor actor, Long id, KnowledgeFileStatusEnum expected,
            KnowledgeFileStatusEnum next, Map<String, Object> metadata) {
        updateDocument(ownedUpdate(actor, id)
                .eq(KnowledgeDocument::getFileStatus, expected.code())
                .set(KnowledgeDocument::getFileStatus, next.code())
                .set(KnowledgeDocument::getMetadata, metadata,
                        "typeHandler=com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler"));
    }

    /**
     * 执行文档条件更新，并确认恰好更新一条记录，无返回值。
     *
     * @param update 包含文档归属、预期状态和允许修改字段的更新条件
     * @throws BusinessException 更新数量不为一，文档状态发生冲突
     */
    private void updateDocument(LambdaUpdateWrapper<KnowledgeDocument> update) {
        if (knowledgeDocumentMapper.update(null, update) != 1) {
            throw conflict();
        }
    }

    /**
     * 构造本人私有文档的更新条件，并设置本次更新时间。
     *
     * @param actor 已认证操作者
     * @param id 待更新文档编号
     * @return 限定编号、私有范围和用户归属的更新条件
     */
    private LambdaUpdateWrapper<KnowledgeDocument> ownedUpdate(CurrentActor actor, Long id) {
        return new LambdaUpdateWrapper<KnowledgeDocument>().eq(KnowledgeDocument::getId, id)
                .eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.USER.getCode())
                .eq(KnowledgeDocument::getUserId, actor.userId())
                .set(KnowledgeDocument::getUpdatedAt, LocalDateTime.now(clock));
    }

    /**
     * 校验文档原文件处于可用状态，无返回值。
     *
     * @param document 已完成归属校验的文档
     * @throws BusinessException 原文件处于不可用状态
     */
    private static void requireReady(KnowledgeDocument document) {
        if (!Objects.equals(document.getFileStatus(), KnowledgeFileStatusEnum.READY.code())) {
            throw conflict();
        }
    }
    /**
     * 创建用于报告文档状态冲突的业务异常，无参数。
     *
     * @return 表示知识文档当前状态不允许执行操作的业务异常
     */
    private static BusinessException conflict() {
        return new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT);
    }

    /**
     * 校验文件提交请求中的文档标题，无返回值。
     *
     * @param request 文档提交请求，标题必须非空白且不超过 500 个字符
     * @throws BusinessException 标题缺失、为空白或超过长度上限
     */
    private static void validateRequest(KnowledgeDocumentRequest request) {
        if (request.title() == null || request.title().isBlank() || request.title().length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "请提供标题和 PDF 或 Markdown 文件");
        }
    }

    /**
     * 组合文档业务分类和已校验的原文件属性，生成用于持久化的元数据。
     *
     * @param request 已通过业务校验的文档请求
     * @param file 已完成上传校验的原文件描述
     * @return 包含业务分类、原始文件名、大小和内容类型的元数据
     */
    private Map<String, Object> fileMetadata(KnowledgeDocumentRequest request, StoredFile file) {
        Map<String, Object> metadata = buildMetadata(request);
        metadata.put("fileName", file.fileName());
        metadata.put("fileSize", file.fileSize());
        metadata.put("contentType", file.contentType());
        return metadata;
    }

    /**
     * 根据文档标题和可选来源信息识别业务分类，并生成默认业务元数据。
     *
     * @param request 已通过业务校验的文档请求
     * @return 包含文档分类、默认岗位方向、难度和来源优先级的业务元数据
     */
    private Map<String, Object> buildMetadata(KnowledgeDocumentRequest request) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        String lower = (request.title() + " " + Objects.requireNonNullElse(request.content(), ""))
                .toLowerCase(Locale.ROOT);

        // 1.根据标题和可选来源中的关键词识别文档业务分类。
        String category = "general";
        if (lower.contains("学习路径") || lower.contains("成长路径") || lower.contains("roadmap")) {
            category = "learning_path";
        } else if (lower.contains("职业规划") || lower.contains("求职建议") || lower.contains("career")) {
            category = "career_planning";
        } else if (lower.contains("行业趋势") || lower.contains("就业趋势") || lower.contains("trend")) {
            category = "industry_trend";
        }

        // 2.保存分类和默认业务属性，供检索及报告筛选使用。
        metadata.put("docCategory", category);
        metadata.put("roleType", "default");
        metadata.put("difficulty", "basic");
        metadata.put("sourcePriority", 1);
        return metadata;
    }
    /**
     * 根据文档编号生成供客户端访问的原文件下载地址。
     *
     * @param document 已登记且具有有效编号的文档
     * @return 相对于应用接口根路径的原文件下载地址
     */
    private static String downloadPath(KnowledgeDocument document) {
        return "/knowledge-document/" + document.getId() + "/download";
    }

    /**
     * 复制允许向客户端公开的文档元数据，并提供原文件恢复状态。
     *
     * @param document 已完成归属校验的文档，元数据必须非空
     * @return 移除待替换和旧文件内部信息、包含原文件恢复标记的元数据副本
     */
    private static Map<String, Object> publicMetadata(KnowledgeDocument document) {
        Map<String, Object> metadata = new LinkedHashMap<>(document.getMetadata());
        boolean canRestore = metadata.containsKey("pendingKey")
                && Objects.equals(document.getFileStatus(), KnowledgeFileStatusEnum.FAILED.code());
        List.of("pendingFile", "pendingKey", "pendingTitle", "retiredFile").forEach(metadata::remove);
        metadata.put("canRestoreOriginal", canRestore);
        return metadata;
    }

    /**
     * 组装文档写入结果，提供下载地址及可公开的元数据。
     *
     * @param document 已完成写入的知识文档
     * @return 文档写入响应
     */
    private KnowledgeDocumentResponse toResponse(KnowledgeDocument document) {
        return new KnowledgeDocumentResponse(document.getId(), document.getUserId(),
                downloadPath(document), document.getFileStatus(), document.getTitle(),
                document.getContentHash(), document.getEmbeddingStatus(), document.getChunkCount(),
                document.getLastEmbeddedAt(), document.getLastError(), publicMetadata(document));
    }

    /**
     * 组装文档查询结果，提供下载地址、处理状态及可公开的元数据。
     *
     * @param document 已完成归属校验的知识文档
     * @return 文档公开查询响应
     */
    private KnowledgeDocumentPublicResponse toPublicResponse(KnowledgeDocument document) {
        return new KnowledgeDocumentPublicResponse(document.getId(), downloadPath(document),
                document.getFileStatus(), document.getTitle(),
                KnowledgeEmbeddingStatusEnum.fromCode(document.getEmbeddingStatus()).getName(),
                document.getLastEmbeddedAt(), document.getLastError(), publicMetadata(document));
    }
}
