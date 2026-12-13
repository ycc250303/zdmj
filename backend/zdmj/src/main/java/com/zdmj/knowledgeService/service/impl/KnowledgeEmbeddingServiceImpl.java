package com.zdmj.knowledgeService.service.impl;

import com.zdmj.knowledgeService.service.EmbeddingService;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.document.DocumentTextExtractor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.config.KnowledgeDocumentConfig;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import com.zdmj.knowledgeService.service.KnowledgeFileStorageService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TextSplitter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 知识文档向量化服务，负责文本提取、分块、模型嵌入、片段持久化及处理状态维护。
 * 为用户文档和系统资料提供共用的片段生成及批量写入能力，并校验用户归属和并发处理结果。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeEmbeddingServiceImpl implements KnowledgeEmbeddingService {

    /** 单次模型请求包含的文本片段数量上限。 */
    private static final int EMBEDDING_BATCH_SIZE = 10;
    private static final int INSERT_BATCH_SIZE = 500;

    private final TextSplitter textSplitter;
    private final EmbeddingService embeddingService;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final KnowledgeVectorMapper knowledgeVectorMapper;
    private final DocumentTextExtractor textExtractor;
    /** 读取用户文件时获取原文件存储服务，系统资料导入无需装配用户文件目录。 */
    private final ObjectProvider<KnowledgeFileStorageService> fileStorageProvider;
    private final TransactionTemplate transactionTemplate;
    private final KnowledgeDocumentConfig documentConfig;
    private final Clock clock;

    /**
     * 完成本人私有文档的文本提取、分块、向量生成和持久化。
     * 模型调用在事务外执行，单条条件更新登记状态，结果保存使用短事务并核对文件快照。
     *
     * @param actor      已认证操作者，包含用于校验文档归属和调用模型的用户编号
     * @param documentId 待向量化的本人私有文档编号
     * @param fileKey 本次预期处理的服务器文件标识
     * @return 本次成功提交的文档快照
     * @throws BusinessException        文档不可见、原文件不可用、处理状态冲突、文本解析或向量化保存失败
     * @throws IllegalArgumentException 模型返回空向量或包含非有限数值
     * @throws IllegalStateException    模型返回数量或片段写入数量不符合预期
     */
    @Override
    public KnowledgeDocument embed(CurrentActor actor, Long documentId, String fileKey) {
        // 1.按预期文件登记处理，只有成功登记的请求可以读取文件
        KnowledgeDocument document = knowledgeDocumentMapper.startEmbedding(documentId, actor.userId(), fileKey,
                LocalDateTime.now(clock));
        if (document == null) {
            throw writeError(actor, documentId);
        }
        log.info("开始向量化并存储知识库: documentId={}, userId={}", documentId, actor.userId());
        try {
            // 2.在事务外提取正文并调用模型
            var rows = generateUser(actor, fileKey);
            KnowledgeDocument saved = save(actor, document, rows);
            log.info("向量化完成: documentId={}, chunks={}", documentId, rows.size());
            return saved;
        } catch (RuntimeException cause) {
            // 3.仅登记仍属于本次文件的处理失败
            markFailed(actor, documentId, fileKey, cause);
            throw cause;
        }
    }

    /**
     * 根据文档归属区分文档不可见和文件状态已变化。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @return 本次条件更新未命中的业务异常
     */
    private BusinessException writeError(CurrentActor actor, Long id) {
        return new BusinessException(knowledgeDocumentMapper.findOwned(id, actor.userId()) == null
                ? ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND : ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT);
    }

    /**
     * 标记本次向量处理失败，登记失败时将异常附加到原始原因，无返回值。
     * @param actor 已认证操作者
     * @param id 文档编号
     * @param fileKey 处理时的文件标识
     * @param cause 处理失败的原始原因
     */
    private void markFailed(CurrentActor actor, Long id, String fileKey, RuntimeException cause) {
        try {
            int count = knowledgeDocumentMapper.failEmbedding(id, actor.userId(), fileKey,
                    "文档处理失败，请重新处理", LocalDateTime.now(clock));
            if (count == 0) {
                throw writeError(actor, id);
            }
            if (count != 1) {
                throw new IllegalStateException("登记向量失败数量异常：" + count);
            }
        } catch (RuntimeException markingFailure) {
            cause.addSuppressed(markingFailure);
        }
    }

    /**
     * 提取本人文件正文并生成向量，文档归属与处理资格由调用方通过条件更新确认。
     * @param actor 已认证操作者
     * @param fileKey 已登记的个人文件标识
     * @return 待发布的向量片段
     */
    @Override
    public List<KnowledgeVector> generateUser(CurrentActor actor, String fileKey) {
        return generate(extract(actor, fileKey), texts -> embeddingService.embed(actor, texts));
    }

    /**
     * 使用系统资料的模型配置生成向量，供导入流程统一发布。
     * @param text 已提取的系统资料正文
     * @return 按正文顺序排列的向量片段
     */
    @Override
    public List<KnowledgeVector> generateSystem(String text) {
        return generate(text, embeddingService::embedSystem);
    }

    /**
     * 生成完整正文的知识片段及对应向量，供用户文档和系统资料保存流程共用。
     *
     * @param text         已由文档解析器规范化的完整正文
     * @param embed        根据一批文本生成对应向量的模型调用函数
     * @return 按正文顺序排列的片段，包含向量、序号、内容摘要和 Token 估算数量，文档关联由保存流程设置
     * @throws BusinessException        分块结果为空
     * @throws IllegalArgumentException 模型返回空向量或包含非有限数值
     * @throws IllegalStateException    模型返回的向量数量与文本数量不一致
     */
    private List<KnowledgeVector> generate(String text,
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
                row.setEmbedding(KnowledgeEmbeddingService.toVector(embeddings.get(index)));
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
     * 在同一事务内更新文档完成信息并替换全部向量，任一批次失败时全部回滚。
     * @param actor 已认证操作者
     * @param document 开始处理时取得的文档编号、文件标识和原片段数
     * @param rows 已生成的向量片段
     * @return 本次事务保存的文档
     */
    private KnowledgeDocument save(CurrentActor actor, KnowledgeDocument document, List<KnowledgeVector> rows) {
        Long id = document.getId();
        String fileKey = document.getContent();
        return transactionTemplate.execute(status -> {
            // 1.先确认文件及处理状态，阻止删除或替换后的旧请求写入片段
            if (knowledgeDocumentMapper.lockEmbedding(id, actor.userId(), fileKey) == null) {
                throw writeError(actor, id);
            }
            // 2.最后一批写入成功后再读取应用时钟，记录实际完成时间
            writeUser(id, actor.userId(), document.getChunkCount(), rows);
            KnowledgeDocument result = knowledgeDocumentMapper.finishEmbedding(id, actor.userId(), fileKey, rows.size(),
                    LocalDateTime.now(clock));
            if (result == null) {
                throw new IllegalStateException("向量写入后未取得已完成的文档");
            }
            return result;
        });
    }

    /**
     * 读取知识文档原文件，按知识库配置的容量提取完整文本。
     *
     * @param actor    已认证操作者
     * @param fileKey 已完成归属校验的文件标识
     * @return 规范化后的完整文本
     * @throws BusinessException 文本超过配置容量、文件读取失败或解析失败
     */
    private String extract(CurrentActor actor, String fileKey) {
        try (InputStream input = fileStorageProvider.getObject().openInputStream(actor, fileKey)) {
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
     * @param previous   当前文件原有的片段数，零表示没有旧片段
     * @param rows       已完成向量生成且按正文顺序排列的非空片段
     * @throws IllegalArgumentException 待写入片段为空
     * @throws IllegalStateException    任意批次插入数量异常，由调用方事务回滚
     */
    @Override
    public void writeUser(Long documentId, Long userId, int previous, List<KnowledgeVector> rows) {
        checkRows(rows);
        if (previous > 0) {
            knowledgeVectorMapper.deleteByDocumentIdAndUserId(documentId, userId);
        }
        write(documentId, rows);
    }

    /**
     * 在调用方事务内替换已锁定的系统文档片段，无返回值。
     *
     * @param documentId     已锁定或本事务新增的系统文档编号
     * @param expectedChunks 比较阶段读取的旧片段数量，零表示没有旧片段
     * @param rows           已完成向量生成且按正文顺序排列的非空片段
     * @throws IllegalArgumentException 待写入片段为空
     * @throws IllegalStateException    删除或任意批次插入数量异常，由调用方事务回滚
     */
    @Override
    public void replaceSystem(Long documentId, int expectedChunks, List<KnowledgeVector> rows) {
        checkRows(rows);
        if (expectedChunks > 0) {
            deleteSystem(documentId, expectedChunks);
        }
        write(documentId, rows);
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
     * 设置知识片段的文档关联，并按批次完整写入，无返回值。
     *
     * @param documentId 片段所属文档编号
     * @param rows       已完成向量生成且需要写入的非空片段
     * @throws IllegalStateException 任意批次写入数量与待写入数量不一致，由调用方事务回滚
     */
    private void write(Long documentId, List<KnowledgeVector> rows) {
        // 1.为全部片段设置所属文档编号，来源由检索时关联的文档提供
        for (var row : rows) {
            row.setDocumentId(documentId);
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
     * 校验片段集合满足完整替换契约，无返回值。
     * @param rows 待写入的非空片段集合
     * @throws IllegalArgumentException 集合为空或没有片段
     */
    private static void checkRows(List<KnowledgeVector> rows) {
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
