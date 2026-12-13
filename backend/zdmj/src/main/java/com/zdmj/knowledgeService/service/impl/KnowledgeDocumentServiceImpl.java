package com.zdmj.knowledgeService.service.impl;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.exception.ProblemDetailSupport;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.PageRequests;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentResponse;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentRequest;
import com.zdmj.knowledgeService.dto.StoredFile;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import com.zdmj.knowledgeService.enums.KnowledgeEmbeddingStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeFileStatusEnum;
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
 * 管理本人知识文档的创建、更新、删除、下载和重试，协调原文件与向量的生命周期。
 * 按归属和预期状态更新文档，跨表写入使用短事务，文件读写和模型调用在事务外执行。
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class KnowledgeDocumentServiceImpl implements KnowledgeDocumentService {
    private static final String PENDING_KEY = "pendingKey";
    private static final String RETIRED_FILE = "retiredFile";
    private static final List<String> PUBLIC_FIELDS = List.of(
            "fileName", "fileSize", "contentType", "docCategory", "roleType", "difficulty", "sourcePriority");

    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final KnowledgeEmbeddingService knowledgeEmbeddingService;
    private final KnowledgeFileStorageService fileStorageService;
    private final KnowledgeVectorMapper knowledgeVectorMapper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    /**
     * 保存本人文档原文件及摘要，向量由独立请求生成。
     *
     * @param actor   已认证操作者
     * @param request 文档标题及业务信息
     * @param file    上传原文件
     * @return 已保存且待处理的文档
     */
    @Override
    public KnowledgeDocumentResponse create(CurrentActor actor, KnowledgeDocumentRequest request, MultipartFile file) {
        // 1.登记原文件，保留编号供写入失败后清理
        checkTitle(request.title());
        StoredFile target = fileStorageService.prepare(actor, file);
        Long id = knowledgeDocumentMapper.insertDocument(actor.userId(), target.key(), request.title().trim(),
                fileMetadata(request, target), LocalDateTime.now(clock));
        if (id == null) {
            throw new IllegalStateException("未取得新增知识文档编号");
        }

        // 2.写入和确认文件，失败时保留本次登记
        try {
            String hash = fileStorageService.save(actor, target, file);
            return toView(saved(knowledgeDocumentMapper.confirmFile(
                    id,
                    actor.userId(),
                    target.key(),
                    hash,
                    LocalDateTime.now(clock))));
        } catch (RuntimeException cause) {
            throw fileError(actor, id, target.key(), null, cause);
        }
    }

    /**
     * 更新本人文档标题，或保存待替换文件供后续处理。
     *
     * @param actor   已认证操作者
     * @param request 文档编号及更新信息
     * @param file    可选的替换原文件
     * @return 更新后的文档响应
     */
    @Override
    public KnowledgeDocumentResponse update(CurrentActor actor, KnowledgeDocumentRequest request, MultipartFile file) {
        checkTitle(request.title());
        return file == null ? edit(actor, request) : replace(actor, request, file);
    }

    /**
     * 删除本人文档及全部原文件和向量，清理失败时保留删除中状态，无返回值。
     *
     * @param actor 已认证操作者
     * @param id    文档编号
     */
    @Override
    public void delete(CurrentActor actor, Long id) {
        // 1.先登记删除状态，磁盘清理失败时允许继续删除
        KnowledgeDocument document = knowledgeDocumentMapper.startDelete(id, actor.userId(), LocalDateTime.now(clock));
        if (document == null) {
            throw writeError(actor, id);
        }
        fileStorageService.delete(actor, document.getContent());
        for (String field : List.of(PENDING_KEY, RETIRED_FILE)) {
            String key = (String) document.getMetadata().get(field);
            if (key != null) {
                fileStorageService.delete(actor, key);
            }
        }

        // 2.向量通过文档校验归属，必须先删除向量
        transactionTemplate.executeWithoutResult(status -> {
            knowledgeVectorMapper.deleteByDocumentIdAndUserId(id, actor.userId());
            checkResult(knowledgeDocumentMapper.deleteOwned(id, actor.userId(), document.getContent()));
        });
    }

    /**
     * 查询本人文档的公开信息。
     *
     * @param actor 已认证操作者
     * @param id    文档编号
     * @return 隐藏内部文件标识的文档视图
     */
    @Override
    public KnowledgeDocumentResponse get(CurrentActor actor, Long id) {
        return toView(getOwned(actor, id));
    }

    /**
     * 分页查询本人文档，按创建时间及编号倒序排列。
     *
     * @param actor 已认证操作者
     * @param page  页码，可省略
     * @param limit 每页数量，可省略
     * @return 文档分页视图
     */
    @Override
    public PageDTO<KnowledgeDocumentResponse> page(CurrentActor actor, Integer page, Integer limit) {
        var result = knowledgeDocumentMapper.pageOwned(
                PageRequests.toPage(PageRequests.normalize(page, limit)), actor.userId());
        return PageDTO.from(result, result.getRecords().stream().map(this::toView).toList());
    }

    /**
     * 下载本人可用的原文件，保留中文附件名称及原始字节。
     *
     * @param actor 已认证操作者
     * @param id    文档编号
     * @return 附件响应，输入流由 HTTP 响应转换器关闭
     */
    @Override
    public ResponseEntity<Resource> download(CurrentActor actor, Long id) {
        KnowledgeDocument document = getOwned(actor, id);
        checkReady(document);
        Map<String, Object> metadata = document.getMetadata();
        String name = Objects.requireNonNull(metadata.get("fileName"), "缺少原始文件名").toString();
        String type = Objects.requireNonNull(metadata.get("contentType"), "缺少文件类型").toString();
        long size = ((Number) Objects.requireNonNull(metadata.get("fileSize"), "缺少文件大小")).longValue();
        if (size <= 0) {
            throw new IllegalArgumentException("文件长度无效");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(type)).contentLength(size)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(name, StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(new InputStreamResource(fileStorageService.openInputStream(actor, document.getContent())));
    }

    /**
     * 同步生成文档向量、发布替换版本或恢复上次失败的文件操作。
     *
     * @param actor 已认证操作者
     * @param id    文档编号
     * @return 本次重新处理完成后的文档响应
     */
    @Override
    public KnowledgeDocumentResponse retry(CurrentActor actor, Long id) {
        KnowledgeDocument document = getOwned(actor, id);
        if (canRestore(document)) {
            document = restore(actor, document);
            if (document.getEmbeddingStatus() == KnowledgeEmbeddingStatusEnum.SUCCESS.getCode()) {
                return toView(document);
            }
        } else if (document.getMetadata().containsKey(PENDING_KEY)) {
            return toView(clean(actor, process(actor, document)));
        } else if (document.getMetadata().containsKey(RETIRED_FILE)) {
            document = clean(actor, document);
            if (document.getEmbeddingStatus() == KnowledgeEmbeddingStatusEnum.SUCCESS.getCode()) {
                return toView(document);
            }
        }
        try {
            return toView(knowledgeEmbeddingService.embed(actor, id, document.getContent()));
        } catch (RuntimeException cause) {
            throw error(id, cause);
        }
    }

    /** 单实例启动时释放上次进程中断的文件及向量处理状态，无参数、无返回值。 */
    @EventListener(ApplicationStartedEvent.class)
    public void recover() {
        knowledgeDocumentMapper.recover("处理被中断，请重新处理文档", LocalDateTime.now(clock));
    }

    /**
     * 更新标题及业务分类，保留原文件属性和向量信息。
     * 
     * @param actor   已认证操作者
     * @param request 更新信息，来源可为下载地址或当前文件标识
     * @return 更新后的文档
     */
    private KnowledgeDocumentResponse edit(CurrentActor actor, KnowledgeDocumentRequest request) {
        Long id = request.id();
        String key = downloadPath(id).equals(request.content()) ? null : request.content();
        KnowledgeDocument result = knowledgeDocumentMapper.edit(id, actor.userId(), key, request.title().trim(),
                metadata(request), LocalDateTime.now(clock));
        if (result == null) {
            KnowledgeDocument current = getOwned(actor, id);
            checkReady(current);
            if (key != null && !key.equals(current.getContent())) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "替换原文件请提交文件表单");
            }
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT);
        }
        return toView(result);
    }

    /**
     * 保存待替换文件和摘要，保留当前已发布版本。
     * 
     * @param actor   已认证操作者
     * @param request 新标题和文档编号
     * @param file    替换文件
     * @return 当前公开版本及待处理标记
     */
    private KnowledgeDocumentResponse replace(CurrentActor actor, KnowledgeDocumentRequest request,
            MultipartFile file) {
        // 1.登记待写入文件，保留旧文件及其向量
        StoredFile target = fileStorageService.prepare(actor, file);
        Long id = request.id();
        KnowledgeDocument current = knowledgeDocumentMapper.startReplace(id, actor.userId(), target.key(),
                LocalDateTime.now(clock));
        if (current == null) {
            throw writeError(actor, id);
        }

        // 2.只保存待替换文件，第二个请求负责生成向量及发布
        try {
            String hash = fileStorageService.save(actor, target, file);
            Map<String, Object> pending = fileMetadata(request, target);
            pending.put("contentHash", hash);
            pending.put("title", request.title().trim());
            return toView(saved(knowledgeDocumentMapper.stageFile(id, actor.userId(), current.getContent(),
                    target.key(), pending, LocalDateTime.now(clock))));
        } catch (RuntimeException cause) {
            throw fileError(actor, id, current.getContent(), target.key(), cause);
        }
    }

    /**
     * 取得本次待替换任务后生成完整向量，再与新文件共同发布。
     * 
     * @param actor    已认证操作者
     * @param document 已发布的原文档
     * @return 本次发布成功的文档
     */
    private KnowledgeDocument process(CurrentActor actor, KnowledgeDocument document) {
        Long id = document.getId();
        String key = (String) document.getMetadata().get(PENDING_KEY);
        KnowledgeDocument pending = knowledgeDocumentMapper.startPending(id, actor.userId(), key,
                LocalDateTime.now(clock));
        if (pending == null) {
            throw writeError(actor, id);
        }
        try {
            // 1.文件内容相同且原向量有效时，只更新文件和展示信息
            Map<?, ?> file = (Map<?, ?>) pending.getMetadata().get("pendingFile");
            boolean reuse = file.get("contentHash").equals(pending.getContentHash())
                    && pending.getEmbeddingStatus() == KnowledgeEmbeddingStatusEnum.SUCCESS.getCode();
            List<KnowledgeVector> rows = reuse ? List.of() : knowledgeEmbeddingService.generateUser(actor, key);
            // 2.在同一事务发布文件和向量，任一写入失败时保留原版本
            return transactionTemplate.execute(status -> {
                KnowledgeDocument saved = knowledgeDocumentMapper.switchFile(id, actor.userId(), pending.getContent(),
                        key, reuse ? pending.getChunkCount() : rows.size(), reuse,
                        LocalDateTime.now(clock));
                if (saved == null) {
                    throw writeError(actor, id);
                }
                if (!reuse) {
                    knowledgeEmbeddingService.writeUser(id, actor.userId(), pending.getChunkCount(), rows);
                }
                return saved;
            });
        } catch (RuntimeException cause) {
            throw fileError(actor, id, pending.getContent(), key, cause);
        }
    }

    /**
     * 删除失败替换留下的文件并恢复原件。
     * 
     * @param actor    已认证操作者
     * @param document 可恢复的文档
     * @return 恢复后的文档
     */
    private KnowledgeDocument restore(CurrentActor actor, KnowledgeDocument document) {
        String pending = (String) document.getMetadata().get(PENDING_KEY);
        fileStorageService.delete(actor, pending);
        return saved(knowledgeDocumentMapper.restoreFile(document.getId(), actor.userId(), document.getContent(),
                pending, LocalDateTime.now(clock)));
    }

    /**
     * 清理发布新文件后遗留的旧文件。
     * 
     * @param actor    已认证操作者
     * @param document 已发布的新文档
     * @return 清理后的文档
     */
    private KnowledgeDocument clean(CurrentActor actor, KnowledgeDocument document) {
        String retired = (String) document.getMetadata().get(RETIRED_FILE);
        fileStorageService.delete(actor, retired);
        return saved(knowledgeDocumentMapper.clearRetired(document.getId(), actor.userId(), document.getContent(),
                retired, LocalDateTime.now(clock)));
    }

    /**
     * 核对文件操作完成时的条件写入结果，拒绝过期请求。
     * 
     * @param document 本次写入返回的文档
     * @return 本次成功写入的文档
     */
    private static KnowledgeDocument saved(KnowledgeDocument document) {
        if (document == null) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT);
        }
        return document;
    }

    /**
     * 登记文件失败，保留原始错误和登记失败的附加原因。
     * 
     * @param actor   已认证操作者
     * @param id      文档编号
     * @param key     当前原文件标识
     * @param pending 待替换标识，首次创建时为空
     * @param cause   原始错误
     * @return 含文档编号的问题详情
     */
    private ErrorResponseException fileError(CurrentActor actor, Long id, String key, String pending,
            RuntimeException cause) {
        try {
            checkResult(knowledgeDocumentMapper.failFile(id, actor.userId(), key, pending, LocalDateTime.now(clock)));
        } catch (RuntimeException markingFailure) {
            cause.addSuppressed(markingFailure);
        }
        return error(id, cause);
    }

    /**
     * 为已登记文档的处理错误附加编号，保留业务错误语义和原始原因。
     *
     * @param id    文档编号
     * @param cause 原始失败原因
     * @return 可交由统一异常处理器输出的问题详情异常
     */
    private ErrorResponseException error(Long id, RuntimeException cause) {
        ErrorCode code = cause instanceof BusinessException business
                ? business.getErrorCode()
                : ErrorCode.SYSTEM_EXCEPTION;
        var problem = ProblemDetailSupport.of(code,
                cause instanceof BusinessException ? cause.getMessage() : code.getMessage());
        problem.setProperty("documentId", id);
        log.error("知识文档处理失败: documentId={}", id, cause);
        return new ErrorResponseException(code.getHttpStatus(), problem, cause);
    }

    /**
     * 获取本人私有文档，记录缺失或无权访问时返回相同错误。
     * 
     * @param actor 已认证操作者
     * @param id    文档编号
     * @return 本人文档
     */
    private KnowledgeDocument getOwned(CurrentActor actor, Long id) {
        KnowledgeDocument document = knowledgeDocumentMapper.findOwned(id, actor.userId());
        if (document == null) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND);
        }
        return document;
    }

    /**
     * 仅在条件写入未命中时区分不可见和状态冲突。
     * 
     * @param actor 已认证操作者
     * @param id    文档编号
     * @return 文档对应的业务异常
     */
    private BusinessException writeError(CurrentActor actor, Long id) {
        return new BusinessException(knowledgeDocumentMapper.findOwned(id, actor.userId()) == null
                ? ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND
                : ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT);
    }

    /**
     * 校验已登记文档的单条状态变更，无返回值。
     * 
     * @param count 影响行数
     */
    private static void checkResult(int count) {
        if (count == 0) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT);
        }
        if (count != 1) {
            throw new IllegalStateException("知识文档写入数量异常：" + count);
        }
    }

    /**
     * 校验原文件可用，无返回值。
     *
     * @param document 待校验文档
     */
    private static void checkReady(KnowledgeDocument document) {
        if (!Objects.equals(document.getFileStatus(), KnowledgeFileStatusEnum.READY.code())) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT);
        }
    }

    /**
     * 校验标题满足文档保存约束，无返回值。
     *
     * @param title 原始标题，不能为空白且最多五百个字符
     */
    private static void checkTitle(String title) {
        if (title == null || title.isBlank() || title.length() > 500) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "文档标题长度必须为 1 至 500 个字符");
        }
    }

    /**
     * 组合业务分类和原文件属性。
     *
     * @param request 已校验的文档请求
     * @param file    可信原文件描述
     * @return 可持久化的文档元数据
     */
    private Map<String, Object> fileMetadata(KnowledgeDocumentRequest request, StoredFile file) {
        Map<String, Object> metadata = metadata(request);
        metadata.put("fileName", file.fileName());
        metadata.put("fileSize", file.fileSize());
        metadata.put("contentType", file.contentType());
        return metadata;
    }

    /**
     * 根据标题及可选来源内容生成业务分类和默认元数据。
     *
     * @param request 已校验的文档请求
     * @return 文档业务元数据
     */
    private Map<String, Object> metadata(KnowledgeDocumentRequest request) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        String lower = (request.title() + " " + Objects.requireNonNullElse(request.content(), ""))
                .toLowerCase(Locale.ROOT);
        String category = "general";
        if (lower.contains("学习路径") || lower.contains("成长路径") || lower.contains("roadmap")) {
            category = "learning_path";
        } else if (lower.contains("职业规划") || lower.contains("求职建议") || lower.contains("career")) {
            category = "career_planning";
        } else if (lower.contains("行业趋势") || lower.contains("就业趋势") || lower.contains("trend")) {
            category = "industry_trend";
        }
        metadata.put("docCategory", category);
        metadata.put("roleType", "default");
        metadata.put("difficulty", "basic");
        metadata.put("sourcePriority", 1);
        return metadata;
    }

    /**
     * 判断当前已发布文件是否可用于知识检索。
     * 
     * @param document 本人文档
     * @return 文件可用且向量已成功生成时为真
     */
    private boolean searchable(KnowledgeDocument document) {
        return document.getFileStatus() == KnowledgeFileStatusEnum.READY.code()
                && document.getEmbeddingStatus() == KnowledgeEmbeddingStatusEnum.SUCCESS.getCode();
    }

    /**
     * 判断失败替换是否保留了可恢复的原件。
     * 
     * @param document 本人文档
     * @return 是否允许恢复
     */
    private boolean canRestore(KnowledgeDocument document) {
        return document.getMetadata().containsKey(PENDING_KEY)
                && (document.getFileStatus() == KnowledgeFileStatusEnum.FAILED.code()
                        || Boolean.TRUE.equals(document.getMetadata().get("pendingFailed")));
    }

    /**
     * 提取允许返回客户端的文件和业务属性。
     * 
     * @param document 本人文档
     * @return 公开元数据及恢复权限
     */
    private Map<String, Object> publicMetadata(KnowledgeDocument document) {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> metadata = document.getMetadata();
        for (String field : PUBLIC_FIELDS) {
            if (metadata.containsKey(field)) {
                result.put(field, metadata.get(field));
            }
        }
        boolean restore = canRestore(document);
        result.put("canRestoreOriginal", restore);
        result.put("processingPending",
                metadata.containsKey("pendingFile") && !restore && !metadata.containsKey("pendingRunning"));
        result.put("replacing", metadata.containsKey(PENDING_KEY) && !restore);
        result.put("cleanupPending", metadata.containsKey(RETIRED_FILE));
        return result;
    }

    /**
     * 生成受控的原文件下载路径。
     * 
     * @param id 文档编号
     * @return 下载路径
     */
    private String downloadPath(Long id) {
        return "/knowledge-document/" + id + "/download";
    }

    /**
     * 组装详情和分页共用的公开视图。
     * 
     * @param document 本人文档
     * @return 向量状态为名称的查询结果
     */
    private KnowledgeDocumentResponse toView(KnowledgeDocument document) {
        KnowledgeEmbeddingStatusEnum status = KnowledgeEmbeddingStatusEnum.fromCode(document.getEmbeddingStatus());
        return new KnowledgeDocumentResponse(document.getId(), downloadPath(document.getId()),
                document.getFileStatus(), document.getTitle(), status == null ? null : status.getName(),
                document.getLastEmbeddedAt(), document.getLastError(), publicMetadata(document), searchable(document));
    }
}
