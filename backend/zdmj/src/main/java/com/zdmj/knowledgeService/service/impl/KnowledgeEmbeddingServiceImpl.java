package com.zdmj.knowledgeService.service.impl;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.document.DocumentTextExtractor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.config.KnowledgeDocumentConfig;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentSource;
import com.zdmj.knowledgeService.dto.PreparedKnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.EmbeddingService;
import com.zdmj.knowledgeService.service.KnowledgeDocumentService;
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
     * @param actor      已认证操作者，包含用于校验文档归属的用户编号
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
        checkScope(KnowledgeScopeEnum.USER, actor);
        KnowledgeDocument document = knowledgeDocumentMapper.startEmbedding(documentId, actor.userId(), fileKey,
                LocalDateTime.now(clock));
        if (document == null) {
            throw writeError(actor, documentId);
        }
        log.info("开始向量化并存储知识库: documentId={}, userId={}", documentId, actor.userId());
        try {
            // 2.在事务外提取正文并调用模型
            var rows = generate(fileStorageProvider.getObject().openInputStream(actor, fileKey));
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
     * 为个人替换或系统导入准备文档，复用有效片段时跳过读取、解析和模型调用。
     * @param previous 已确认归属的原文档，新增时为空
     * @param source 业务入口验证的文件或系统正文来源
     * @return 待发布的文档及片段
     */
    @Override
    public PreparedKnowledgeDocument prepare(KnowledgeDocument previous, KnowledgeDocumentSource source) {
        if (previous != null && source.hash().equals(previous.getContentHash())
                && KnowledgeDocumentService.isSearchable(previous.getFileStatus(), previous.getEmbeddingStatus())) {
            return new PreparedKnowledgeDocument(source, true, previous.getChunkCount(), List.of());
        }
        var rows = generate(source.reader().get());
        return new PreparedKnowledgeDocument(source, false, rows.size(), rows);
    }

    /**
     * 提取完整正文并按原文顺序生成知识片段及向量，在调用模型前关闭输入流。
     * @param input 通过来源校验后打开的正文输入流
     * @return 包含向量、序号、内容摘要和 Token 估算数量的片段，文档关联由保存流程设置
     * @throws BusinessException 文件读取、正文解析或分块失败
     * @throws IllegalArgumentException 模型返回空向量或包含非有限数值
     * @throws IllegalStateException 模型返回的向量数量与文本数量不一致
     */
    private List<KnowledgeVector> generate(InputStream input) {
        String text;
        try (input) {
            text = textExtractor.extractText(input, documentConfig.maxExtractedChars());
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, "知识文档原文件读取失败", exception);
        }
        // 1.按统一规则拆分完整正文，拒绝没有片段的处理结果。
        List<Document> chunks = textSplitter.apply(List.of(new Document(text)));
        if (chunks.isEmpty()) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_DOCUMENT_EMBEDDING_FAILED, "分块结果为空");
        }
        List<KnowledgeVector> rows = new ArrayList<>(chunks.size());
        // 2.分批调用平台模型，由嵌入服务核对返回数量。
        for (int start = 0; start < chunks.size(); start += EMBEDDING_BATCH_SIZE) {
            var texts = chunks.subList(start, Math.min(start + EMBEDDING_BATCH_SIZE, chunks.size()))
                    .stream().map(Document::getText).toList();
            var embeddings = embeddingService.embed(texts);
            // 3.按正文顺序组装向量、片段序号、内容摘要和 Token 估算数量。
            for (int index = 0; index < texts.size(); index++) {
                String content = texts.get(index);
                var row = new KnowledgeVector();
                row.setEmbedding(KnowledgeEmbeddingService.toVector(embeddings.get(index)));
                row.setContent(content);
                row.setChunkIndex(start + index);
                row.setChunkHash(hash(content));
                row.setTokenCount(Math.max(1, content.length() / 4));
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
            replace(KnowledgeScopeEnum.USER, actor, id, document.getChunkCount(), rows);
            KnowledgeDocument result = knowledgeDocumentMapper.finishEmbedding(id, actor.userId(), fileKey, rows.size(),
                    LocalDateTime.now(clock));
            if (result == null) {
                throw new IllegalStateException("向量写入后未取得已完成的文档");
            }
            return result;
        });
    }

    /**
     * 在调用方事务内按所属范围删除旧片段，系统资料额外核对快照数量，无返回值。
     * @param scope 服务端指定的个人或系统范围
     * @param actor 个人文档所属的已认证操作者，系统导入为空
     * @param documentId 已核对归属的文档编号
     * @param expectedChunks 片段原数量，系统导入取自发布前快照
     */
    @Override
    public void delete(KnowledgeScopeEnum scope, CurrentActor actor, Long documentId, int expectedChunks) {
        checkScope(scope, actor);
        if (scope == KnowledgeScopeEnum.USER) {
            knowledgeVectorMapper.deleteByDocumentIdAndUserId(documentId, actor.userId());
        } else if (knowledgeVectorMapper.deleteSystemByDocumentId(documentId) != expectedChunks) {
            throw new IllegalStateException("系统旧片段删除数量与读取数量不一致，文档编号=" + documentId);
        }
    }

    /**
     * 校验写入范围与操作身份匹配，学习路径不参与文档发布，无返回值。
     * @param scope 业务入口指定的文档范围
     * @param actor 个人文档所属的已认证操作者，系统导入为空
     */
    private void checkScope(KnowledgeScopeEnum scope, CurrentActor actor) {
        if (scope == KnowledgeScopeEnum.USER) {
            if (actor == null) {
                throw new BusinessException(ErrorCode.USER_NOT_LOGIN);
            }
        } else if (scope != KnowledgeScopeEnum.SYSTEM || actor != null) {
            throw new IllegalArgumentException("文档范围与写入身份不匹配");
        }
    }

    /**
     * 在发布事务内完整替换文档片段，先校验新片段，再按来源限制删除旧片段，无返回值。
     * @param scope 服务端指定的个人或系统范围
     * @param actor 个人文档所属的已认证操作者，系统导入为空
     * @param documentId 已锁定或本事务新增的文档编号
     * @param previous 原有片段数，零表示无需删除
     * @param rows 按正文顺序排列的新片段
     * @throws IllegalStateException 任意批次写入数量与待写入数量不一致，由调用方事务回滚
     */
    @Override
    public void replace(KnowledgeScopeEnum scope, CurrentActor actor, Long documentId, int previous,
            List<KnowledgeVector> rows) {
        // 1.确认身份和新片段有效后再删除旧片段
        if (rows == null || rows.isEmpty()) {
            throw new IllegalArgumentException("待写入片段不能为空");
        }
        if (previous > 0) {
            delete(scope, actor, documentId, previous);
        } else {
            checkScope(scope, actor);
        }
        // 2.为全部片段设置所属文档编号，来源由检索时关联的文档提供
        for (var row : rows) {
            row.setDocumentId(documentId);
        }
        // 3.按数据库批量上限写入片段，任意批次数量异常时立即终止。
        for (int start = 0; start < rows.size(); start += INSERT_BATCH_SIZE) {
            var batch = rows.subList(start, Math.min(start + INSERT_BATCH_SIZE, rows.size()));
            int inserted = knowledgeVectorMapper.batchInsert(batch);
            if (inserted != batch.size()) {
                throw new IllegalStateException("向量写入数量与分块数量不一致，expected=" + batch.size() + "，actual=" + inserted);
            }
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
