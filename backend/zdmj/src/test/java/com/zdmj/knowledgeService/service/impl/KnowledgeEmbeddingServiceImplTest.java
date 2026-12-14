package com.zdmj.knowledgeService.service.impl;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.document.DocumentTextExtractor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.config.KnowledgeDocumentConfig;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentSource;
import java.time.LocalDateTime;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import com.zdmj.knowledgeService.enums.KnowledgeEmbeddingStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeFileStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.EmbeddingService;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import com.zdmj.knowledgeService.service.KnowledgeFileStorageService;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TextSplitter;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeEmbeddingServiceImplTest {

    private final CurrentActor actor = new CurrentActor(1L);

    private final TextSplitter textSplitter = Mockito.mock(TextSplitter.class);
    private final EmbeddingService embeddingService = Mockito.mock(EmbeddingService.class);
    private final KnowledgeDocumentMapper knowledgeDocumentMapper = Mockito.mock(KnowledgeDocumentMapper.class);
    private final KnowledgeVectorMapper knowledgeVectorMapper = Mockito.mock(KnowledgeVectorMapper.class);
    private final KnowledgeFileStorageService fileStorageService = Mockito.mock(KnowledgeFileStorageService.class);
    private final InputStream input = Mockito.mock(InputStream.class);
    private final DocumentTextExtractor textExtractor = Mockito.mock(DocumentTextExtractor.class);
    private final KnowledgeDocumentConfig documentConfig = new KnowledgeDocumentConfig(200_000);

    @Test
    void 个人替换和系统导入复用同摘要的可检索片段且不读取正文() {
        var service = newService();
        String hash = "a".repeat(64);
        var previous = projectDocument(42L, "user-1/original.md");
        previous.setContentHash(hash);
        previous.setEmbeddingStatus(KnowledgeEmbeddingStatusEnum.SUCCESS.getCode());
        previous.setChunkCount(3);

        var userSource = new KnowledgeDocumentSource("user-1/new.md", hash,
                () -> fileStorageService.openInputStream(actor, "user-1/new.md"));
        var user = service.prepare(previous, userSource);
        assertThat(user.source()).isSameAs(userSource);
        assertThat(user.reuseVectors()).isTrue();
        assertThat(user.chunkCount()).isEqualTo(3);

        var systemSource = new KnowledgeDocumentSource("javaguide:docs/java.md", hash,
                () -> { throw new AssertionError("复用向量时不应读取正文"); });
        previous.setUserId(null);
        previous.setScope(KnowledgeScopeEnum.SYSTEM.getCode());
        previous.setContent(systemSource.key());
        var system = service.prepare(previous, systemSource);
        assertThat(system.source()).isSameAs(systemSource);
        assertThat(system.reuseVectors()).isTrue();
        assertThat(system.chunkCount()).isEqualTo(3);
        verifyNoInteractions(fileStorageService, textExtractor, textSplitter, embeddingService, knowledgeVectorMapper);
    }

    @Test
    void 系统原文件不可用时即使摘要相同也重新提取且使用平台模型() throws IOException {
        String hash = "a".repeat(64);
        var source = new KnowledgeDocumentSource("javaguide:docs/java.md", hash, () -> input);
        var previous = projectDocument(42L, source.key());
        previous.setUserId(null);
        previous.setScope(KnowledgeScopeEnum.SYSTEM.getCode());
        previous.setContentHash(hash);
        previous.setFileStatus(KnowledgeFileStatusEnum.FAILED.code());
        previous.setEmbeddingStatus(KnowledgeEmbeddingStatusEnum.SUCCESS.getCode());
        previous.setChunkCount(3);
        when(textExtractor.extractText(input, documentConfig.maxExtractedChars())).thenReturn("系统正文");
        when(textSplitter.apply(any())).thenReturn(List.of(new Document("系统正文")));
        when(embeddingService.embed(List.of("系统正文"))).thenReturn(List.of(new float[]{0.5f}));

        var prepared = newService().prepare(previous, source);

        assertThat(prepared.reuseVectors()).isFalse();
        assertThat(prepared.chunkCount()).isEqualTo(1);
        assertThat(prepared.rows()).extracting(KnowledgeVector::getContent).containsExactly("系统正文");
        verify(input).close();
        verify(embeddingService).embed(List.of("系统正文"));
        verifyNoInteractions(fileStorageService, knowledgeVectorMapper);
    }

    @Test
    void 未登录时拒绝个人文档处理且不访问文件和模型() {
        var service = newService();
        var failure = assertThrows(BusinessException.class, () -> service.embed(null, 42L, "user-1/test.md"));
        assertEquals(ErrorCode.USER_NOT_LOGIN, failure.getErrorCode());
        verifyNoInteractions(knowledgeDocumentMapper, fileStorageService, embeddingService, knowledgeVectorMapper);
    }

    @Test
    void 写入或删除时拒绝身份与范围不一致及学习路径() {
        var service = newService();
        assertThatThrownBy(() -> service.replace(KnowledgeScopeEnum.USER, null, 42L, 0, rows(1)))
                .isInstanceOf(BusinessException.class).extracting("code").isEqualTo(ErrorCode.USER_NOT_LOGIN.getCode());
        assertThatThrownBy(() -> service.delete(KnowledgeScopeEnum.USER, null, 42L, 1))
                .isInstanceOf(BusinessException.class).extracting("code").isEqualTo(ErrorCode.USER_NOT_LOGIN.getCode());
        for (var scope : List.of(KnowledgeScopeEnum.SYSTEM, KnowledgeScopeEnum.LEARNING_PATH)) {
            assertThatThrownBy(() -> service.replace(scope, actor, 42L, 0, rows(1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.delete(scope, actor, 42L, 1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> service.delete(KnowledgeScopeEnum.LEARNING_PATH, null, 42L, 1))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(knowledgeVectorMapper);
    }

    @Test
    void embedNotFound_shouldThrowDocumentNotFound() {
        when(knowledgeDocumentMapper.findOwned(999L, 1L)).thenReturn(null);
        KnowledgeEmbeddingServiceImpl service = newService();

        BusinessException ex = assertThrows(BusinessException.class, () -> service.embed(actor, 999L, "missing.md"));

        assertEquals(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND.getCode(), ex.getCode());
        verify(knowledgeDocumentMapper).findOwned(999L, 1L);
        verify(knowledgeVectorMapper, never()).deleteByDocumentIdAndUserId(Mockito.anyLong(), Mockito.anyLong());
    }

    @Test
    void 文档属于其他用户_拒绝向量化与删除且不读取文件或调用模型() {
        KnowledgeDocument document = projectDocument(115L, "https://cdn.example.com/private.pdf");
        document.setUserId(2L);
        when(knowledgeDocumentMapper.findOwned(115L, 1L)).thenReturn(null);
        KnowledgeEmbeddingServiceImpl service = newService();

        BusinessException vectorize = assertThrows(BusinessException.class,
                () -> service.embed(actor, 115L, document.getContent()));

        assertEquals(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND.getCode(), vectorize.getCode());
        verify(knowledgeDocumentMapper, never()).lockEmbedding(any(), any(), any());
        Mockito.verifyNoInteractions(textExtractor, textSplitter, embeddingService, knowledgeVectorMapper);
    }

    @Test
    void embed_shouldEmbedOutsideTransactionAndSaveInside() throws Exception {
        KnowledgeDocument kd = projectDocument(110L, "https://cdn.example.com/a.pdf");
        when(knowledgeDocumentMapper.startEmbedding(eq(110L), eq(1L), eq(kd.getContent()), any())).thenReturn(kd);
        KnowledgeDocument saved = projectDocument(110L, kd.getContent());
        saved.setEmbeddingStatus(3);
        saved.setChunkCount(1);
        saved.setLastEmbeddedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        when(knowledgeDocumentMapper.lockEmbedding(eq(110L), eq(1L), eq(kd.getContent()))).thenReturn(kd);
        when(knowledgeDocumentMapper.finishEmbedding(eq(110L), eq(1L), eq(kd.getContent()), eq(1), any())).thenReturn(saved);
        AtomicBoolean inWrite = new AtomicBoolean(false);
        when(fileStorageService.openInputStream(actor, kd.getContent())).thenAnswer(invocation -> {
            assertFalse(inWrite.get());
            return input;
        });
        when(textExtractor.extractText(input, documentConfig.maxExtractedChars())).thenAnswer(invocation -> {
            assertFalse(inWrite.get());
            return "项目说明";
        });
        when(textSplitter.apply(any())).thenReturn(List.of(new Document("项目说明")));
        when(embeddingService.embed(anyList())).thenAnswer(invocation -> {
            assertFalse(inWrite.get());
            return List.of(new float[] {0.25f});
        });
        when(knowledgeVectorMapper.batchInsert(any())).thenAnswer(invocation -> {
            assertTrue(inWrite.get());
            return 1;
        });
        KnowledgeEmbeddingServiceImpl service = newService(writingTemplate(inWrite));

        KnowledgeDocument completed = service.embed(actor, 110L, kd.getContent());

        assertThat(completed.getContent()).isEqualTo(kd.getContent());
        assertThat(completed.getEmbeddingStatus()).isEqualTo(KnowledgeEmbeddingStatusEnum.SUCCESS.getCode());
        assertThat(completed.getChunkCount()).isEqualTo(1);
        assertThat(completed.getLastEmbeddedAt()).isNotNull();

        verify(knowledgeDocumentMapper).finishEmbedding(eq(110L), eq(1L), eq(kd.getContent()), eq(1), any());
        InOrder order = inOrder(fileStorageService, textExtractor, input, embeddingService, knowledgeVectorMapper);
        order.verify(fileStorageService).openInputStream(Mockito.same(actor), Mockito.eq(kd.getContent()));
        order.verify(textExtractor).extractText(input, documentConfig.maxExtractedChars());
        order.verify(input).close();
        order.verify(embeddingService).embed(anyList());
        order.verify(knowledgeVectorMapper).deleteByDocumentIdAndUserId(110L, 1L);
        order.verify(knowledgeVectorMapper).batchInsert(any());
    }

    @Test
    void embed_whenEmbedFails_shouldMarkFailedWithoutDeletingVectors() throws Exception {
        KnowledgeDocument kd = projectDocument(120L, "https://cdn.example.com/b.pdf");
        when(knowledgeDocumentMapper.startEmbedding(eq(120L), eq(1L), eq(kd.getContent()), any())).thenReturn(kd);
        when(fileStorageService.openInputStream(actor, kd.getContent())).thenReturn(input);
        when(textExtractor.extractText(input, documentConfig.maxExtractedChars())).thenReturn("正文");
        when(textSplitter.apply(any())).thenReturn(IntStream.range(0, 11)
                .mapToObj(index -> new Document("正文" + index)).toList());
        when(embeddingService.embed(anyList()))
                .thenReturn(IntStream.range(0, 10).mapToObj(index -> new float[] {0.5f}).toList())
                .thenThrow(new RuntimeException("embed down"));
        KnowledgeEmbeddingServiceImpl service = newService();

        RuntimeException ex = assertThrows(RuntimeException.class, () -> service.embed(actor, 120L, kd.getContent()));

        assertEquals("embed down", ex.getMessage());
        verify(knowledgeDocumentMapper).failEmbedding(any(), eq(1L), any(), any(), any());
        verify(knowledgeVectorMapper, never()).deleteByDocumentIdAndUserId(120L, 1L);
        verify(knowledgeVectorMapper, never()).batchInsert(any());
        verify(embeddingService, times(2)).embed(anyList());
    }

    @Test
    void embed_whenContentChangesBeforeSave_shouldNotReplaceVectors() throws Exception {
        KnowledgeDocument loaded = projectDocument(130L, "https://cdn.example.com/old.pdf");
        KnowledgeDocument changed = projectDocument(130L, "https://cdn.example.com/new.pdf");
        when(knowledgeDocumentMapper.startEmbedding(eq(130L), eq(1L), eq(loaded.getContent()), any())).thenReturn(loaded);
        when(knowledgeDocumentMapper.findOwned(130L, 1L)).thenReturn(changed);
        when(fileStorageService.openInputStream(actor, loaded.getContent())).thenReturn(input);
        when(textExtractor.extractText(input, documentConfig.maxExtractedChars())).thenReturn("旧正文");
        when(textSplitter.apply(any())).thenReturn(List.of(new Document("旧正文")));
        doReturn(List.of(new float[] {0.5f})).when(embeddingService).embed(anyList());
        KnowledgeEmbeddingServiceImpl service = newService();

        BusinessException ex = assertThrows(BusinessException.class, () -> service.embed(actor, 130L, loaded.getContent()));

        assertEquals(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode(), ex.getCode());
        verify(knowledgeVectorMapper, never()).batchInsert(any());
        verify(embeddingService).embed(anyList());
    }

    @Test
    void 原文件读取失败返回存储故障且不调用嵌入模型() throws Exception {
        KnowledgeDocument document = projectDocument(140L, "user-1/original.md");
        when(knowledgeDocumentMapper.startEmbedding(eq(140L), eq(1L), eq(document.getContent()), any())).thenReturn(document);
        when(fileStorageService.openInputStream(actor, document.getContent())).thenReturn(input);
        IOException cause = new IOException("read failed");
        when(textExtractor.extractText(input, documentConfig.maxExtractedChars())).thenThrow(cause);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> newService().embed(actor, 140L, document.getContent()));

        assertEquals(ErrorCode.FILE_STORAGE_UNAVAILABLE, failure.getErrorCode());
        assertEquals(cause, failure.getCause());
        verify(input).close();
        Mockito.verifyNoInteractions(textSplitter, embeddingService, knowledgeVectorMapper);
        verify(knowledgeDocumentMapper).failEmbedding(any(), eq(1L), any(), any(), any());
    }

    @Test
    void 文本超过容量立即失败且不调用嵌入模型() throws Exception {
        KnowledgeDocument document = projectDocument(150L, "user-1/over-limit.md");
        when(knowledgeDocumentMapper.startEmbedding(eq(150L), eq(1L), eq(document.getContent()), any())).thenReturn(document);
        when(fileStorageService.openInputStream(actor, document.getContent())).thenReturn(input);
        BusinessException cause = new BusinessException(ErrorCode.VALIDATION_ERROR, "文档提取文本超过允许长度：200000");
        when(textExtractor.extractText(input, documentConfig.maxExtractedChars())).thenThrow(cause);

        assertEquals(cause, assertThrows(BusinessException.class,
                () -> newService().embed(actor, 150L, document.getContent())));

        verify(input).close();
        Mockito.verifyNoInteractions(textSplitter, embeddingService, knowledgeVectorMapper);
        verify(knowledgeDocumentMapper).failEmbedding(any(), eq(1L), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void 向量写入数量异常_立即终止且不保存成功状态(int count) throws Exception {
        KnowledgeDocument document = projectDocument(110L, "user-1/test.md");
        when(knowledgeDocumentMapper.startEmbedding(eq(110L), eq(1L), eq(document.getContent()), any())).thenReturn(document);
        when(knowledgeDocumentMapper.lockEmbedding(eq(110L), eq(1L), eq(document.getContent()))).thenReturn(document);
        when(fileStorageService.openInputStream(actor, document.getContent())).thenReturn(input);
        when(textExtractor.extractText(input, documentConfig.maxExtractedChars())).thenReturn("文档");
        when(textSplitter.apply(any())).thenReturn(List.of(new Document("文档")));
        when(embeddingService.embed(anyList())).thenReturn(List.of(new float[]{0.25f}));
        when(knowledgeVectorMapper.batchInsert(any())).thenReturn(count);

        var failure = assertThrows(IllegalStateException.class,
                () -> newService().embed(actor, 110L, document.getContent()));

        assertTrue(failure.getMessage().contains("向量写入数量"));
        assertNull(document.getLastEmbeddedAt());
        verify(knowledgeDocumentMapper, never()).finishEmbedding(any(), any(), any(), anyInt(), any());
        verify(knowledgeDocumentMapper).failEmbedding(any(), eq(1L), any(), any(), any());
    }

    @Test
    void 预期原文件已被替换_拒绝登记且不读取文件或调用模型() {
        KnowledgeDocument current = projectDocument(160L, "user-1/new.md");
        when(knowledgeDocumentMapper.findOwned(160L, 1L)).thenReturn(current);

        assertThatThrownBy(() -> newService().embed(actor, 160L, "user-1/old.md"))
                .isInstanceOf(BusinessException.class).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());

        verify(knowledgeDocumentMapper, never()).lockEmbedding(any(), any(), any());
        verifyNoInteractions(fileStorageService, textExtractor, textSplitter, embeddingService, knowledgeVectorMapper);
    }

    @Test
    void 登记向量处理中发生并发冲突_不读取文件或调用模型() {
        KnowledgeDocument current = projectDocument(160L, "user-1/original.md");
        when(knowledgeDocumentMapper.findOwned(160L, 1L)).thenReturn(current);

        assertThatThrownBy(() -> newService().embed(actor, 160L, current.getContent()))
                .isInstanceOf(BusinessException.class).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());

        verifyNoInteractions(fileStorageService, textExtractor, textSplitter, embeddingService, knowledgeVectorMapper);
    }

    @Test
    void 向量转换验证空值有限数值及完整格式() {
        assertEquals("[1.0,-2.5,3.25]", KnowledgeEmbeddingService.toVector(new float[] {1, -2.5f, 3.25f}));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeEmbeddingService.toVector(null));
        assertThrows(IllegalArgumentException.class, () -> KnowledgeEmbeddingService.toVector(new float[0]));
        for (float invalid : new float[] {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class,
                    () -> KnowledgeEmbeddingService.toVector(new float[] {invalid}));
        }
    }

    private KnowledgeEmbeddingServiceImpl newService() {
        return newService(executingTemplate());
    }

    private KnowledgeEmbeddingServiceImpl newService(TransactionTemplate transactionTemplate) {
        return new KnowledgeEmbeddingServiceImpl(
                textSplitter, embeddingService, knowledgeDocumentMapper, knowledgeVectorMapper,
                textExtractor, new StaticListableBeanFactory(Map.of("fileStorageService", fileStorageService))
                        .getBeanProvider(KnowledgeFileStorageService.class),
                transactionTemplate, documentConfig, Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    private static TransactionTemplate executingTemplate() {
        PlatformTransactionManager manager = Mockito.mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(Mockito.mock(TransactionStatus.class));
        return new TransactionTemplate(manager);
    }

    /**
     * 创建能够记录事务执行范围的模板。
     * @param inWrite 当前是否处于写入事务
     * @return 使用模拟事务管理器并记录执行范围的模板
     */
    private static TransactionTemplate writingTemplate(AtomicBoolean inWrite) {
        PlatformTransactionManager manager = Mockito.mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(Mockito.mock(TransactionStatus.class));
        TransactionTemplate template = spy(new TransactionTemplate(manager));
        doAnswer(invocation -> {
            inWrite.set(true);
            try {
                return invocation.callRealMethod();
            } finally {
                inWrite.set(false);
            }
        }).when(template).execute(any());
        return template;
    }

    private static KnowledgeDocument projectDocument(Long id, String content) {
        KnowledgeDocument document = new KnowledgeDocument();
        document.setId(id);
        document.setUserId(1L);
        document.setScope(KnowledgeScopeEnum.USER.getCode());
        document.setContent(content);
        document.setFileStatus(1);
        document.setEmbeddingStatus(2);
        document.setChunkCount(1);
        return document;
    }


    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 两种来源按同一批量规则保存文档关联和片段顺序(boolean system) {
        var rows = rows(501);
        List<List<KnowledgeVector>> saved = new ArrayList<>();
        when(knowledgeVectorMapper.deleteSystemByDocumentId(42L)).thenReturn(1);
        when(knowledgeVectorMapper.batchInsert(anyList())).thenAnswer(call -> {
            List<KnowledgeVector> batch = call.getArgument(0);
            saved.add(List.copyOf(batch));
            return batch.size();
        });

        replace(system, rows);

        assertThat(saved).extracting(List::size).containsExactly(500, 1);
        assertThat(saved.stream().flatMap(List::stream).toList()).containsExactlyElementsOf(rows);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getDocumentId()).isEqualTo(42L);
            assertThat(row.getMetadata()).isNull();
        });
        assertThat(rows).extracting(KnowledgeVector::getChunkIndex).containsExactlyElementsOf(IntStream.range(0, 501).boxed().toList());
        var order = inOrder(knowledgeVectorMapper);
        if (system) {
            order.verify(knowledgeVectorMapper).deleteSystemByDocumentId(42L);
            verify(knowledgeVectorMapper, never()).deleteByDocumentIdAndUserId(any(), any());
        } else {
            order.verify(knowledgeVectorMapper).deleteByDocumentIdAndUserId(42L, 7L);
            verify(knowledgeVectorMapper, never()).deleteSystemByDocumentId(any());
        }
        order.verify(knowledgeVectorMapper, times(2)).batchInsert(anyList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 第二批写入数量异常立即终止后续批次(boolean system) {
        when(knowledgeVectorMapper.deleteSystemByDocumentId(42L)).thenReturn(1);
        when(knowledgeVectorMapper.batchInsert(anyList())).thenReturn(500, 0);

        assertThatThrownBy(() -> replace(system, rows(1001))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("向量写入数量");
        verify(knowledgeVectorMapper, times(2)).batchInsert(anyList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 数据库异常保留原始原因并立即终止(boolean system) {
        when(knowledgeVectorMapper.deleteSystemByDocumentId(42L)).thenReturn(1);
        var failure = new DataAccessResourceFailureException("测试数据库故障");
        when(knowledgeVectorMapper.batchInsert(anyList())).thenThrow(failure);

        assertThatThrownBy(() -> replace(system, rows(501))).isSameAs(failure);
        verify(knowledgeVectorMapper).batchInsert(anyList());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 2})
    void 系统旧片段删除数量异常时禁止插入(int deleted) {
        when(knowledgeVectorMapper.deleteSystemByDocumentId(42L)).thenReturn(deleted);
        assertThatThrownBy(() -> newService().replace(KnowledgeScopeEnum.SYSTEM, null, 42L, 1, rows(1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("删除数量");
        verify(knowledgeVectorMapper, never()).batchInsert(anyList());
    }

    @Test
    void 新增和刚替换的个人文档没有旧片段时直接写入() {
        when(knowledgeVectorMapper.batchInsert(anyList())).thenReturn(1);
        newService().replace(KnowledgeScopeEnum.USER, new CurrentActor(7L), 42L, 0, rows(1));
        verify(knowledgeVectorMapper, never()).deleteByDocumentIdAndUserId(any(), any());
        verify(knowledgeVectorMapper).batchInsert(anyList());
    }

    @Test
    void 新增系统文档没有旧片段时直接写入() {
        when(knowledgeVectorMapper.batchInsert(anyList())).thenReturn(1);
        newService().replace(KnowledgeScopeEnum.SYSTEM, null, 42L, 0, rows(1));
        verify(knowledgeVectorMapper, never()).deleteSystemByDocumentId(any());
        verify(knowledgeVectorMapper).batchInsert(anyList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 待写入片段为空时禁止删除或插入(boolean system) {
        assertThatThrownBy(() -> replace(system, List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replace(system, null)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(knowledgeVectorMapper);
    }

    private void replace(boolean system, List<KnowledgeVector> rows) {
        if (system) { newService().replace(KnowledgeScopeEnum.SYSTEM, null, 42L, 1, rows); }
        else { newService().replace(KnowledgeScopeEnum.USER, new CurrentActor(7L), 42L, 1, rows); }
    }

    private static List<KnowledgeVector> rows(int count) {
        return IntStream.range(0, count).mapToObj(index -> {
            var row = new KnowledgeVector();
            row.setDocumentId(99L);
            row.setChunkIndex(index);
            return row;
        }).toList();
    }
}
