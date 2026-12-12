package com.zdmj.knowledgeService.service.impl;

import com.zdmj.knowledgeService.service.KnowledgeFileStorageService;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Function;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TextSplitter;
import java.io.InputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.zdmj.aiService.api.EmbeddingGateway;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.document.DocumentTextExtractor;
import com.zdmj.knowledgeService.config.KnowledgeDocumentConfig;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import com.zdmj.knowledgeService.enums.KnowledgeEmbeddingStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeFileStatusEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识文档向量化服务，负责文本提取、分块、模型嵌入、片段持久化及处理状态维护。
 * 为用户文档和系统资料提供共用的片段生成及批量写入能力，并校验用户归属和并发处理结果。
 */
@Slf4j
@Service
@AllArgsConstructor
public class KnowledgeEmbeddingServiceImpl implements KnowledgeEmbeddingService {

    /** 单次模型请求包含的文本片段数量上限。 */
    private static final int EMBEDDING_BATCH_SIZE = 10;
    private static final int INSERT_BATCH_SIZE = 500;

    private final TextSplitter textSplitter;
    private final EmbeddingGateway embeddingGateway;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final KnowledgeVectorMapper knowledgeVectorMapper;
    private final DocumentTextExtractor textExtractor;
    /** 读取用户文件时获取原文件存储服务，系统资料导入无需装配用户文件目录。 */
    private final ObjectProvider<KnowledgeFileStorageService> fileStorageProvider;
    private final TransactionTemplate transactionTemplate;
    private final KnowledgeDocumentConfig documentConfig;
    private final Clock clock;

    /**
     * 完成本人私有文档的文本提取、分块、向量生成和持久化，无返回值。
     * 模型调用在事务外执行，单条条件更新登记状态，结果保存使用短事务并核对文件快照。
     *
     * @param actor      已认证操作者，包含用于校验文档归属和调用模型的用户编号
     * @param documentId 待向量化的本人私有文档编号
     * @throws BusinessException        文档不可见、原文件不可用、处理状态冲突、文本解析或向量化保存失败
     * @throws IllegalArgumentException 模型返回空向量或包含非有限数值
     * @throws IllegalStateException    模型返回数量或片段写入数量不符合预期
     */
    @Override
    public void vectorizeAndStore(CurrentActor actor, Long documentId) {
        // 1.校验本人文档并登记进行中状态，保留本次处理的文件快照。
        KnowledgeDocument document = beginEmbedding(actor, documentId);
        log.info("开始向量化并存储知识库: documentId={}, userId={}", documentId, actor.userId());
        try {
            // 2.在事务外提取正文并生成全部向量，再以短事务提交结果。
            List<KnowledgeVector> rows = generateVectors(
                    textSplitter,
                    extractText(actor, document),
                    texts -> embeddingGateway.embed(actor, texts));
            completeEmbedding(actor, document, rows);
            log.info("向量化完成: documentId={}, chunks={}", documentId, rows.size());
        } catch (RuntimeException exception) {
            // 3.按快照登记失败，状态更新异常作为附加原因保留。
            try {
                failEmbedding(actor, document);
            } catch (RuntimeException markingFailure) {
                exception.addSuppressed(markingFailure);
            }
            throw exception;
        }
    }

    /**
     * 校验本人私有文档并登记开始处理，阻止重复处理及不可用文件进入模型流程。
     *
     * @param actor      已认证操作者
     * @param documentId 待处理的文档编号
     * @return 已通过归属校验的原文件快照
     * @throws BusinessException 文档不可见、文件不可用或已有处理正在进行
     */
    private KnowledgeDocument beginEmbedding(CurrentActor actor, Long documentId) {
        KnowledgeDocument document = knowledgeDocumentMapper.selectById(documentId);
        if (document == null || !actor.userId().equals(document.getUserId())
                || !Objects.equals(document.getScope(), KnowledgeScopeEnum.USER.getCode())) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND);
        }
        if (knowledgeDocumentMapper.update(null, ownedFileUpdate(actor, document)
                .ne(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.RUNNING.getCode())
                .set(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.RUNNING.getCode())
                .set(KnowledgeDocument::getLastError, null)
                .set(KnowledgeDocument::getUpdatedAt, LocalDateTime.now(clock))) != 1) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT);
        }
        return document;
    }

    /**
     * 为仍属于本次文件快照的进行中处理登记失败，无返回值。
     * 
     * @param actor    已认证操作者
     * @param document 开始处理时的文档快照；已删除或已变化时保留当前状态
     */
    private void failEmbedding(CurrentActor actor, KnowledgeDocument document) {
        knowledgeDocumentMapper.update(null,
                ownedFileUpdate(actor, document)
                        .eq(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.RUNNING.getCode())
                        .set(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.FAILED.getCode())
                        .set(KnowledgeDocument::getLastError, "文档处理失败，请重新处理")
                        .set(KnowledgeDocument::getUpdatedAt, LocalDateTime.now(clock)));
    }

    /**
     * 构造限定用户、私有范围、原文件快照及文件可用状态的更新条件。
     * 
     * @param actor    已认证操作者
     * @param document 开始处理时的文档快照
     * @return 限定同一原文件及用户归属的更新条件
     */
    private LambdaUpdateWrapper<KnowledgeDocument> ownedFileUpdate(CurrentActor actor, KnowledgeDocument document) {
        return new LambdaUpdateWrapper<KnowledgeDocument>()
                .eq(KnowledgeDocument::getId, document.getId())
                .eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.USER.getCode())
                .eq(KnowledgeDocument::getUserId, actor.userId())
                .eq(KnowledgeDocument::getContent, document.getContent())
                .eq(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.READY.code());
    }

    /**
     * 生成完整正文的知识片段及对应向量，供用户文档和系统资料保存流程共用。
     *
     * @param textSplitter 按统一规则处理正文的分块器
     * @param text         已由文档解析器规范化的完整正文
     * @param embed        根据一批文本生成对应向量的模型调用函数
     * @return 按正文顺序排列的片段，包含向量、序号、内容摘要和 Token 估算数量，文档关联及来源由保存流程设置
     * @throws BusinessException        分块结果为空
     * @throws IllegalArgumentException 模型返回空向量或包含非有限数值
     * @throws IllegalStateException    模型返回的向量数量与文本数量不一致
     */
    static List<KnowledgeVector> generateVectors(TextSplitter textSplitter, String text,
            Function<List<String>, List<float[]>> embed) {
        // 1.按统一规则拆分完整正文，拒绝没有片段的处理结果。
        List<Document> chunks = textSplitter.apply(List.of(new Document(text)));
        if (chunks.isEmpty()) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_EMBEDDING_FAILED, "分块结果为空");
        }
        List<KnowledgeVector> rows = new ArrayList<>(chunks.size());
        // 2.按模型批量上限生成向量，校验每批返回数量与文本数量一致。
        for (int start = 0; start < chunks.size(); start += EMBEDDING_BATCH_SIZE) {
            var texts = chunks.subList(start, Math.min(start + EMBEDDING_BATCH_SIZE, chunks.size()))
                    .stream().map(Document::getText).toList();
            var embeddings = embed.apply(texts);
            if (embeddings == null || embeddings.size() != texts.size()) {
                throw new IllegalStateException("嵌入结果数量与文本数量不一致");
            }
            // 3.按正文顺序组装向量、片段序号、内容摘要和 Token 估算数量。
            for (int index = 0; index < texts.size(); index++) {
                String content = texts.get(index);
                var row = new KnowledgeVector();
                row.setEmbedding(toPgVector(embeddings.get(index)));
                row.setContent(content);
                row.setChunkIndex(start + index);
                row.setChunkHash(hash(content));
                row.setTokenCount(content.isBlank() ? 0 : Math.max(1, content.length() / 4));
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * 将有限且非空的向量转换为 PostgreSQL 字面量，供入库与检索共用。
     *
     * @param vector 非空且各元素均为有限数值的向量
     * @return pgvector 格式的向量字面量
     * @throws IllegalArgumentException 向量为空或包含非有限数值
     */
    static String toPgVector(float[] vector) {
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
     * 在短事务中锁定并校验文件快照，完整替换片段并提交成功结果，无返回值。
     *
     * @param actor    已认证操作者
     * @param document 开始处理时的文档快照
     * @param rows     已完成向量生成且按正文顺序排列的非空片段
     * @throws BusinessException        文档不可见、文件或处理状态变化，或者完成状态更新数量不为一
     * @throws IllegalArgumentException 待写入片段为空
     * @throws IllegalStateException    片段写入数量不符合预期，由调用方事务回滚
     */
    private void completeEmbedding(CurrentActor actor, KnowledgeDocument document, List<KnowledgeVector> rows) {
        transactionTemplate.executeWithoutResult(status -> {
            // 1.锁定本人文档，核对文件快照及处理状态，防止删除或替换期间保存过时结果。
            KnowledgeDocument current = knowledgeDocumentMapper.selectOwnedForUpdate(document.getId(), actor.userId());
            if (current == null) {
                throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND);
            }
            if (!Objects.equals(document.getContent(), current.getContent())
                    || !Objects.equals(current.getFileStatus(), KnowledgeFileStatusEnum.READY.code())
                    || !Objects.equals(current.getEmbeddingStatus(), KnowledgeEmbeddingStatusEnum.RUNNING.getCode())) {
                throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_EMBEDDING_FAILED, "文档内容已变化");
            }
            // 2.替换全部片段，持有行锁期间文件及状态不会被其他事务修改。
            replaceUser(document.getId(), actor.userId(), rows);
            LocalDateTime completedAt = LocalDateTime.now(clock);
            if (knowledgeDocumentMapper.update(null, new LambdaUpdateWrapper<KnowledgeDocument>()
                    .eq(KnowledgeDocument::getId, document.getId())
                    .eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.USER.getCode())
                    .eq(KnowledgeDocument::getUserId, actor.userId())
                    .set(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.SUCCESS.getCode())
                    .set(KnowledgeDocument::getChunkCount, rows.size())
                    .set(KnowledgeDocument::getLastEmbeddedAt, completedAt)
                    .set(KnowledgeDocument::getLastError, null)
                    .set(KnowledgeDocument::getUpdatedAt, completedAt)) != 1) {
                throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_EMBEDDING_FAILED);
            }
        });
    }

    /**
     * 读取知识文档原文件，按知识库配置的容量提取完整文本。
     *
     * @param actor    已认证操作者
     * @param document 已完成归属校验的知识文档
     * @return 规范化后的完整文本
     * @throws BusinessException 文本超过配置容量、文件读取失败或解析失败
     */
    private String extractText(CurrentActor actor, KnowledgeDocument document) {
        try (InputStream input = fileStorageProvider.getObject().openInputStream(actor, document.getContent())) {
            return textExtractor.extractText(input, documentConfig.maxExtractedChars());
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, "知识文档原文件读取失败", exception);
        }
    }

    /**
     * 在调用方事务内替换已锁定的本人私有文档片段，无返回值。
     *
     * @param documentId 已锁定的私有文档编号
     * @param userId     文档所属用户编号，用于限制旧片段的删除范围
     * @param rows       已完成向量生成且按正文顺序排列的非空片段
     * @throws IllegalArgumentException 待写入片段为空
     * @throws IllegalStateException    任意批次插入数量异常，由调用方事务回滚
     */
    void replaceUser(Long documentId, Long userId, List<KnowledgeVector> rows) {
        requireRows(rows);
        knowledgeVectorMapper.deleteByDocumentIdAndUserId(documentId, userId);
        write(documentId, rows, Map.of("DocumentId", String.valueOf(documentId),
                "source", "/knowledge-document/" + documentId + "/download"));
    }

    /**
     * 在调用方事务内替换已锁定的系统文档片段，无返回值。
     *
     * @param documentId     已锁定或本事务新增的系统文档编号
     * @param expectedChunks 比较阶段读取的旧片段数量，零表示没有旧片段
     * @param sourceUrl      已校验的原文地址，用于设置检索来源
     * @param rows           已完成向量生成且按正文顺序排列的非空片段
     * @throws IllegalArgumentException 待写入片段为空
     * @throws IllegalStateException    删除或任意批次插入数量异常，由调用方事务回滚
     */
    @Override
    public void replaceSystem(Long documentId, int expectedChunks, String sourceUrl, List<KnowledgeVector> rows) {
        requireRows(rows);
        if (expectedChunks > 0) {
            deleteSystem(documentId, expectedChunks);
        }
        write(documentId, rows, Map.of("source", sourceUrl));
    }

    /**
     * 删除已锁定系统文档的旧片段，并校验删除数量，无返回值。
     *
     * @param documentId     已锁定的系统文档编号
     * @param expectedChunks 比较阶段读取的预期旧片段数量
     * @throws IllegalStateException 删除数量与预期不一致，由调用方事务回滚
     */
    @Override
    public void deleteSystem(Long documentId, int expectedChunks) {
        if (knowledgeVectorMapper.deleteSystemByDocumentId(documentId) != expectedChunks) {
            throw new IllegalStateException("系统旧片段删除数量与读取数量不一致，文档编号=" + documentId);
        }
    }

    /**
     * 设置知识片段的文档关联和来源元数据，并按批次完整写入，无返回值。
     *
     * @param documentId 片段所属文档编号
     * @param rows       已完成向量生成且需要写入的非空片段
     * @param metadata   供检索和来源展示使用的片段元数据
     * @throws IllegalStateException 任意批次写入数量与待写入数量不一致，由调用方事务回滚
     */
    private void write(Long documentId, List<KnowledgeVector> rows,
            Map<String, Object> metadata) {
        // 1.为全部片段设置所属文档编号及来源元数据。
        for (var row : rows) {
            row.setDocumentId(documentId);
            row.setMetadata(metadata);
        }
        // 2.按数据库批量上限写入片段，任意批次数量异常时立即终止。
        for (int start = 0; start < rows.size(); start += INSERT_BATCH_SIZE) {
            var batch = rows.subList(start, Math.min(start + INSERT_BATCH_SIZE, rows.size()));
            int inserted = knowledgeVectorMapper.batchInsert(batch);
            if (inserted != batch.size()) {
                throw new IllegalStateException("向量写入数量与分块数量不一致，expected=" + batch.size() + "，actual=" + inserted);
            }
        }
    }

    /**
     * 校验待持久化的知识片段集合非空，无返回值。
     *
     * @param rows 待写入的知识片段集合
     * @throws IllegalArgumentException 集合为 null 或没有片段
     */
    private static void requireRows(List<KnowledgeVector> rows) {
        if (rows == null || rows.isEmpty()) {
            throw new IllegalArgumentException("待写入片段不能为空");
        }
    }

    /**
     * 计算知识片段正文的内容摘要，用于记录片段内容的完整性。
     *
     * @param text 待计算摘要的片段正文，按 UTF-8 编码
     * @return 正文的 SHA-256，以 64 位小写十六进制字符串表示
     * @throws IllegalStateException 运行环境不支持 SHA-256 算法
     */
    private static String hash(String text) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
