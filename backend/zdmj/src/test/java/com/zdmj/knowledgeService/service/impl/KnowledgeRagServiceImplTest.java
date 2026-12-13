package com.zdmj.knowledgeService.service.impl;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;

import tools.jackson.databind.ObjectMapper;
import com.zdmj.knowledgeService.service.EmbeddingService;
import com.zdmj.aiService.api.ModelGateway;
import com.zdmj.aiService.api.ModelHistoryMessage;
import com.zdmj.aiService.api.ModelMessageRole;
import com.zdmj.aiService.api.ModelRequest;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.context.AiObservations;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.api.KnowledgeHit;
import com.zdmj.knowledgeService.api.KnowledgeReference;
import com.zdmj.knowledgeService.api.KnowledgeRetrievalResponse;
import com.zdmj.knowledgeService.config.RagConfig;
import com.zdmj.knowledgeService.dto.KnowledgeRetrivalDTO;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import ch.qos.logback.classic.Logger;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeRagServiceImplTest {

    private CurrentActor actor = new CurrentActor(1L);

    private final EmbeddingService embeddingService = Mockito.mock(EmbeddingService.class);
    private final RagConfig ragConfig = new RagConfig();
    private final KnowledgeDocumentMapper knowledgeDocumentMapper = Mockito.mock(KnowledgeDocumentMapper.class);
    private final KnowledgeVectorMapper knowledgeVectorMapper = Mockito.mock(KnowledgeVectorMapper.class);
    private final ModelGateway modelGateway = Mockito.mock(ModelGateway.class);
    private final ObservationRegistry observationRegistry = ObservationRegistry.create();
    private final AiObservations aiObservations = new AiObservations(new ObjectMapper(), false, "test", 20000);

    private void mockVectors(float... vector) {
        Mockito.doAnswer(call -> {
            List<String> queries = call.getArgument(1);
            return queries.stream().map(query -> vector.clone()).toList();
        }).when(embeddingService).embed(any(), any());
    }

    @org.junit.jupiter.api.BeforeEach
    void availableKnowledge() {
        when(knowledgeDocumentMapper.availableScopes(any(), any(), any())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(1);
            Integer shared = call.getArgument(2);
            var scopes = new java.util.ArrayList<Integer>();
            if (ids == null || !ids.isEmpty()) scopes.add(KnowledgeScopeEnum.USER.getCode());
            if (shared != null) scopes.add(shared);
            return scopes;
        });
    }

    @Test
    void 无可用资料时不改写问题也不生成查询向量() {
        when(knowledgeDocumentMapper.availableScopes(any(), any(), any())).thenReturn(List.of());
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        var result = service.retrieveRanked(actor, "求职规划", null, true);
        assertThat(result.hits()).isEmpty();
        assertThat(service.retrieveLearningPaths(actor, "学习规划")).isEmpty();
        Mockito.verifyNoInteractions(modelGateway, embeddingService, knowledgeVectorMapper);
    }

    @Test
    void 只有系统资料时跳过个人库向量检索() {
        ragConfig.getRewrite().setEnabled(false);
        when(knowledgeDocumentMapper.availableScopes(actor.userId(), null, KnowledgeScopeEnum.SYSTEM.getCode()))
                .thenReturn(List.of(KnowledgeScopeEnum.SYSTEM.getCode()));
        mockVectors(0.2f);
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        service.retrieveRanked(actor, "求职规划", null, true);
        verify(knowledgeVectorMapper).searchBySimilarity(Mockito.isNull(), eq(KnowledgeScopeEnum.SYSTEM.getCode()),
                eq("[0.2]"), anyInt());
        Mockito.verifyNoMoreInteractions(knowledgeVectorMapper);
    }

    @Test
    void streamAnswer_withoutSubscription_shouldNotStartRetrievalOrModel() {
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        service.streamAnswer(actor, 1L, answerRequest("问题", null), null, true);
        Mockito.verifyNoInteractions(embeddingService,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway);
    }

    @Test
    void streamAnswer_cancelDuringRetrieval_shouldNotStartAnswer() throws Exception {
        List<Observation.Context> stopped = recordObservations(aiObservations);
        ragConfig.getRewrite().setEnabled(false);
        var started = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        when(embeddingService.embed(any(), any())).thenAnswer(invocation -> {
            started.countDown();
            try {
                if (!new CountDownLatch(1).await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("检索等待取消超时");
                }
            } catch (InterruptedException expected) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("检索已中断", expected);
            }
            throw new IllegalStateException("检索未中断");
        });
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        var subscription = service.streamAnswer(actor, 1L, answerRequest("问题", null), null, false)
                .subscribe(ignored -> { }, ignored -> { });
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            subscription.dispose();
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(stopped).hasSize(1);
                assertEquals("retrieve-knowledge", stopped.getFirst().getName());
            });
            verify(modelGateway, never()).stream(any(), any());
            Mockito.verifyNoInteractions(knowledgeVectorMapper);
        } finally {
            subscription.dispose();
        }
    }

    @Test
    @SuppressWarnings("null")
    void streamAnswer_whenEmbeddingFails_shouldStopBeforeAnswer() {
        actor = new CurrentActor(401L);
        ragConfig.getRewrite().setEnabled(false);
        when(embeddingService.embed(any(), any())).thenThrow(new RuntimeException("embed fail"));
        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.streamAnswer(actor, 13L, answerRequest("hello", null), null, false).collectList().block(Duration.ofSeconds(5)));

        assertEquals(ErrorCode.KNOWLEDGE_RETRIEVAL_FAILED.getCode(), ex.getCode());
        assertInstanceOf(RuntimeException.class, ex.getCause());
        assertEquals("embed fail", ex.getCause().getMessage());
        verify(modelGateway, never()).stream(any(), any());
        verify(knowledgeVectorMapper, never()).searchBySimilarity(any(), any(), any(), anyInt());
    }

    @Test
    @SuppressWarnings("null")
    void streamAnswer_whenRetrievalMisses_shouldUseSystemPrompt() {
        actor = new CurrentActor(401L);
        ragConfig.getRewrite().setEnabled(false);
        mockVectors(0.1f, 0.2f);
        when(knowledgeVectorMapper.searchBySimilarity(401L, KnowledgeScopeEnum.USER.getCode(), "[0.1,0.2]", ragConfig.getSearch().getTopkMedium()))
                .thenReturn(List.of());
        when(modelGateway.stream(same(actor), eq(answerRequest("hello", "system"))))
                .thenReturn(Flux.just("普通问答回复"));
        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        List<String> chunks = service.streamAnswer(actor, 13L, answerRequest("hello", null), null, false).collectList().block();

        assertEquals(List.of("普通问答回复"), chunks);
        verify(knowledgeVectorMapper).searchBySimilarity(401L, KnowledgeScopeEnum.USER.getCode(), "[0.1,0.2]", ragConfig.getSearch().getTopkMedium());
    }

    @Test
    @SuppressWarnings("null")
    void streamAnswerRagHit_shouldUseRagSystemPromptWithContext() {
        actor = new CurrentActor(402L);
        ragConfig.getRewrite().setEnabled(false);

        mockVectors(0.1f, 0.2f);

        KnowledgeRetrivalDTO hit = new KnowledgeRetrivalDTO(1L, 900L, 0, "关键知识片段", 0.9, Map.of("source", "test"), null);

        when(knowledgeVectorMapper.searchBySimilarity(402L, KnowledgeScopeEnum.USER.getCode(), "[0.1,0.2]", ragConfig.getSearch().getTopkMedium()))
                .thenReturn(List.of(hit));
        when(modelGateway.stream(same(actor), argThat((ModelRequest req) -> "hello question".equals(req.message()) && "knowledgebase-rag-system".equals(req.promptName())
                && req.history().equals(answerRequest("unused", null).history()) && "上一轮生成失败".equals(req.historyNotice()))))
                .thenReturn(Flux.just("rag-answer"));

        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        List<String> chunks = service.streamAnswer(actor, 14L, answerRequest("hello question", null), null, false).collectList().block();

        assertEquals(List.of("rag-answer"), chunks);
        verify(knowledgeVectorMapper).searchBySimilarity(402L, KnowledgeScopeEnum.USER.getCode(), "[0.1,0.2]", ragConfig.getSearch().getTopkMedium());
        verify(embeddingService).embed(same(actor), eq(List.of("hello question")));
    }

    @Test
    @SuppressWarnings("null")
    void streamAnswerRewriteEnabled_shouldCallRewritePromptThenRag() {
        actor = new CurrentActor(403L);
        ragConfig.getRewrite().setEnabled(true);
        when(modelGateway.generate(same(actor), argThat((ModelRequest req) -> "raw question".equals(req.message()) && "knowledgebase-query-rewrite".equals(req.promptName()))))
                .thenReturn("rewritten question");

        when(embeddingService.embed(actor, List.of("raw question", "rewritten question")))
                .thenReturn(List.of(new float[] {0.3f, 0.4f}, new float[] {0.6f, 0.7f}));

        KnowledgeRetrivalDTO hit = new KnowledgeRetrivalDTO(2L, 901L, 1, "命中内容", 0.91, null, null);

        when(knowledgeVectorMapper.searchBySimilarity(eq(403L), eq(KnowledgeScopeEnum.USER.getCode()), eq("[0.3,0.4]"), anyInt()))
                .thenReturn(List.of(hit));
        when(modelGateway.stream(same(actor), argThat((ModelRequest req) -> "raw question".equals(req.message()) && "knowledgebase-rag-system".equals(req.promptName())
                && req.history().equals(answerRequest("unused", null).history()) && "上一轮生成失败".equals(req.historyNotice()))))
                .thenReturn(Flux.just("rewritten-rag-answer"));

        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        List<String> chunks = service.streamAnswer(actor, 15L, answerRequest("raw question", null), null, false).collectList().block();

        assertEquals(List.of("rewritten-rag-answer"), chunks);
        verify(embeddingService).embed(same(actor), eq(List.of("raw question", "rewritten question")));
        verify(knowledgeVectorMapper).searchBySimilarity(eq(403L), eq(KnowledgeScopeEnum.USER.getCode()), eq("[0.3,0.4]"), anyInt());
        verify(knowledgeVectorMapper).searchBySimilarity(eq(403L), eq(KnowledgeScopeEnum.USER.getCode()), eq("[0.6,0.7]"), anyInt());
    }

    @Test
    void streamAnswerEmptyDocumentSelection_shouldUseSystemPrompt() {
        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        when(modelGateway.stream(same(actor), eq(answerRequest("hello", "system"))))
                .thenReturn(Flux.just("no-rag"));

        List<String> chunks = service.streamAnswer(actor, 16L, answerRequest("hello", null), List.of(), false).collectList().block();

        assertEquals(List.of("no-rag"), chunks);
        verify(knowledgeVectorMapper, never()).searchBySimilarity(any(), any(), any(), anyInt());
    }

    @Test
    @SuppressWarnings("null")
    void streamAnswerSystemKnowledgeOnly_shouldSearchSystemKbWhenUserDocsDisabled() {
        actor = new CurrentActor(404L);
        ragConfig.getRewrite().setEnabled(false);
        mockVectors(0.5f, 0.6f);

        KnowledgeRetrivalDTO hit = new KnowledgeRetrivalDTO(3L, 902L, 0, "系统库片段", 0.88, null, null);

        when(knowledgeVectorMapper.searchBySimilarity(
                null, KnowledgeScopeEnum.SYSTEM.getCode(), "[0.5,0.6]", ragConfig.getSearch().getTopkMedium()))
                .thenReturn(List.of(hit));
        when(modelGateway.stream(same(actor), argThat((ModelRequest req) -> "system only".equals(req.message()) && "knowledgebase-rag-system".equals(req.promptName())
                && req.history().equals(answerRequest("unused", null).history()) && "上一轮生成失败".equals(req.historyNotice()))))
                .thenReturn(Flux.just("system-rag"));

        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        List<String> chunks = service.streamAnswer(actor, 17L, answerRequest("system only", null), List.of(), true).collectList().block();

        assertEquals(List.of("system-rag"), chunks);
        verify(knowledgeVectorMapper).searchBySimilarity(
                null, KnowledgeScopeEnum.SYSTEM.getCode(), "[0.5,0.6]", ragConfig.getSearch().getTopkMedium());
        verify(knowledgeVectorMapper, never()).searchBySimilarity(eq(404L), any(), any(), anyInt());
    }

    @Test
    void retrieveRankedActorMissing_shouldFailFast() {
        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        assertThrows(NullPointerException.class,
                () -> service.retrieveRanked(null, "hello", List.of(), true));
        assertThrows(NullPointerException.class, () -> service.retrieveLearningPaths(null, "hello"));
        assertThrows(NullPointerException.class, () -> service.resolveReportReferences(null, List.of()));
        Mockito.verifyNoInteractions(embeddingService, knowledgeDocumentMapper);
        verify(knowledgeVectorMapper, never()).searchBySimilarity(any(), any(), any(), anyInt());
    }

    @Test
    void retrieveRanked_whenRewriteFails_shouldStopBeforeEmbedding() {
        ragConfig.getRewrite().setEnabled(true);
        when(modelGateway.generate(eq(new CurrentActor(405L)), any())).thenThrow(new RuntimeException("rewrite fail"));
        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.retrieveRanked(new CurrentActor(405L), "raw question", null, true));

        assertEquals(ErrorCode.KNOWLEDGE_RETRIEVAL_FAILED.getCode(), ex.getCode());
        assertEquals("rewrite fail", ex.getCause().getMessage());
        verify(embeddingService, never()).embed(any(), any());
        verify(knowledgeVectorMapper, never()).searchBySimilarity(any(), any(), any(), anyInt());
        verify(modelGateway, never()).stream(any(), any());
    }

    @Test
    void retrieveRanked_whenRewriteReturnsBlank_shouldStopBeforeEmbedding() {
        ragConfig.getRewrite().setEnabled(true);
        when(modelGateway.generate(eq(new CurrentActor(405L)), any())).thenReturn("  ");
        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.retrieveRanked(new CurrentActor(405L), "raw question", null, true));

        assertEquals(ErrorCode.KNOWLEDGE_RETRIEVAL_FAILED.getCode(), ex.getCode());
        assertEquals("查询改写没有返回可用文本", ex.getMessage());
        verify(embeddingService, never()).embed(any(), any());
        verify(knowledgeVectorMapper, never()).searchBySimilarity(any(), any(), any(), anyInt());
    }

    @Test
    void retrieveRankedBothSourcesOff_shouldReturnEmptyHits() {
        ragConfig.getRewrite().setEnabled(true);
        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        String longQuery = "this is a long enough query to trigger rewrite if search ran";

        KnowledgeRetrievalResponse out = service.retrieveRanked(new CurrentActor(405L), longQuery, List.of(), false);

        assertEquals(List.of(), out.hits());
        assertEquals(longQuery, out.query());
        assertEquals(longQuery, out.rewrittenQuery());
        assertFalse(out.rewriteUsed());
        verify(modelGateway, never()).generate(any(), any());
        verify(knowledgeVectorMapper, never()).searchBySimilarity(any(), any(), any(), anyInt());
    }

    @Test
    @SuppressWarnings("null")
    void retrieveRankedSystemKnowledgeOnly_shouldSearchSystemKb() {
        actor = new CurrentActor(406L);
        ragConfig.getRewrite().setEnabled(false);
        mockVectors(0.5f, 0.6f);

        KnowledgeRetrivalDTO hit = new KnowledgeRetrivalDTO(3L, 902L, 0, "系统库片段", 0.88, null, null);

        when(knowledgeVectorMapper.searchBySimilarity(
                null, KnowledgeScopeEnum.SYSTEM.getCode(), "[0.5,0.6]", ragConfig.getSearch().getTopkMedium()))
                .thenReturn(List.of(hit));

        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        KnowledgeRetrievalResponse out = service.retrieveRanked(actor, "system only", List.of(), true);

        assertEquals(1, out.hits().size());
        assertEquals(3L, out.hits().get(0).id());
        assertEquals("system only", out.query());
        assertFalse(out.rewriteUsed());
        assertEquals(ragConfig.getSearch().getTopkMedium(), out.topK());
        verify(knowledgeVectorMapper).searchBySimilarity(
                null, KnowledgeScopeEnum.SYSTEM.getCode(), "[0.5,0.6]", ragConfig.getSearch().getTopkMedium());
    }

    @Test
    @SuppressWarnings("null")
    void retrieveRankedRewriteEnabled_shouldSearchRawAndRewrittenThenMerge() {
        actor = new CurrentActor(407L);
        ragConfig.getRewrite().setEnabled(true);
        when(modelGateway.generate(same(actor), argThat((ModelRequest req) -> "raw question".equals(req.message()) && "knowledgebase-query-rewrite".equals(req.promptName()))))
                .thenReturn("rewritten question");
        mockVectors(0.3f, 0.4f);

        KnowledgeRetrivalDTO rawHit = new KnowledgeRetrivalDTO(21L, 901L, 0, null, 0.80, null, null);

        KnowledgeRetrivalDTO rewrittenHit = new KnowledgeRetrivalDTO(22L, 901L, 1, null, 0.91, null, null);

        when(knowledgeVectorMapper.searchBySimilarity(
                Mockito.isNull(), eq(KnowledgeScopeEnum.SYSTEM.getCode()), eq("[0.3,0.4]"), anyInt()))
                .thenReturn(List.of(rawHit))
                .thenReturn(List.of(rewrittenHit));

        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        KnowledgeRetrievalResponse out = service.retrieveRanked(actor, "raw question", List.of(), true);

        assertTrue(out.rewriteUsed());
        assertEquals("raw question", out.query());
        assertEquals("rewritten question", out.rewrittenQuery());
        assertEquals(2, out.hits().size());
        assertEquals(22L, out.hits().get(0).id());
        verify(knowledgeVectorMapper, Mockito.times(2)).searchBySimilarity(
                Mockito.isNull(), eq(KnowledgeScopeEnum.SYSTEM.getCode()), eq("[0.3,0.4]"), anyInt());
    }

    @Test
    @SuppressWarnings("null")
    void retrieveRankedShortQuery_shouldRewriteBecauseDualPathKeepsOriginal() {
        actor = new CurrentActor(408L);
        ragConfig.getRewrite().setEnabled(true);
        when(modelGateway.generate(same(actor), argThat((ModelRequest req) -> "Java".equals(req.message()) && "knowledgebase-query-rewrite".equals(req.promptName()))))
                .thenReturn("Java 后端开发");
        mockVectors(0.3f, 0.4f);

        KnowledgeRetrivalDTO hit = new KnowledgeRetrivalDTO(31L, 901L, 0, null, 0.85, null, null);

        when(knowledgeVectorMapper.searchBySimilarity(
                Mockito.isNull(), eq(KnowledgeScopeEnum.SYSTEM.getCode()), eq("[0.3,0.4]"), anyInt()))
                .thenReturn(List.of(hit));

        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        KnowledgeRetrievalResponse out = service.retrieveRanked(actor, "Java", List.of(), true);

        assertTrue(out.rewriteUsed());
        assertEquals("Java", out.query());
        assertEquals("Java 后端开发", out.rewrittenQuery());
        verify(knowledgeVectorMapper, Mockito.times(2)).searchBySimilarity(
                Mockito.isNull(), eq(KnowledgeScopeEnum.SYSTEM.getCode()), eq("[0.3,0.4]"), anyInt());
    }

    @Test
    @SuppressWarnings("null")
    void retrieveRankedMergeOverTopK_shouldTruncateToTopK() {
        actor = new CurrentActor(409L);
        ragConfig.getRewrite().setEnabled(false);
        mockVectors(0.1f, 0.2f);

        int topK = ragConfig.getSearch().getTopkMedium();
        List<KnowledgeRetrivalDTO> overflow = new ArrayList<>();
        for (int i = 0; i < topK + 3; i++) {
            KnowledgeRetrivalDTO hit = new KnowledgeRetrivalDTO((long) i, 900L, i, null, 1.0 - i * 0.01, null, null);

            overflow.add(hit);
        }
        when(knowledgeVectorMapper.searchBySimilarity(
                null, KnowledgeScopeEnum.SYSTEM.getCode(), "[0.1,0.2]", topK))
                .thenReturn(overflow);

        KnowledgeRagServiceImpl service = new KnowledgeRagServiceImpl(
                embeddingService, ragConfig, knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        KnowledgeRetrievalResponse out = service.retrieveRanked(actor, "hello question", List.of(), true);

        assertEquals(topK, out.hits().size());
        assertEquals(0L, out.hits().get(0).id());
        assertEquals((long) (topK - 1), out.hits().get(topK - 1).id());
        verify(embeddingService).embed(same(actor), eq(List.of("hello question")));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 8, 256, 12000})
    void 上下文预算覆盖分隔符标记并保留完整字符(int budget) {
        String longText = "材料😀".repeat(4000);
        String context = captureContext(budget, List.of(
                hit(2L, 2, longText), hit(1L, 0, "第一段"), hit(2L, 1, longText), hit(3L, 0, "  ")));
        assertTrue(context.length() <= budget);
        assertFalse(context.endsWith("\n\n---\n\n"));
        assertFalse(context.equals("…"));
        for (int i = 0; i < context.length(); i++) {
            char c = context.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < context.length() && Character.isLowSurrogate(context.charAt(++i)));
            } else {
                assertFalse(Character.isLowSurrogate(c));
            }
        }
        if (budget >= 256) {
            assertTrue(context.startsWith("第一段\n\n---\n\n"));
            assertTrue(context.endsWith("…"));
        }
    }

    @Test
    void 上下文恰好容纳时保留全文且空内容不选用资料提示词() {
        assertEquals("甲", captureContext(1, List.of(hit(1L, 0, "甲"))));
        assertEquals("甲\n\n---\n\n乙", captureContext(9, List.of(hit(2L, 0, "乙"), hit(1L, 0, "甲"))));
        assertEquals("甲乙…", captureContext(3, List.of(hit(1L, 0, "甲乙丙丁"))));
        assertEquals("", captureContext(1, List.of(hit(1L, 0, "😀甲"))));
        assertEquals("", captureContext(256, List.of(hit(1L, 0, "  "), hit(2L, 0, null))));
    }

    @Test
    void 检索成功和外部失败日志仅包含安全字段并保留异常原因() {
        var logger = (Logger) LoggerFactory.getLogger(ROOT_LOGGER_NAME);
        var ragLogger = (Logger) LoggerFactory.getLogger(KnowledgeRagServiceImpl.class);
        var oldLevel = ragLogger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        logger.addAppender(appender);
        ragLogger.setLevel(Level.DEBUG);
        String secret = "敏感问题与供应商响应标识";
        try {
            ragConfig.getRewrite().setEnabled(true);
            when(modelGateway.generate(any(), any())).thenReturn("敏感改写标识");
            mockVectors(0.1f);
            when(knowledgeVectorMapper.searchBySimilarity(any(), any(), any(), anyInt()))
                    .thenReturn(List.of(new KnowledgeRetrivalDTO(1L, 1L, 0, "敏感文档标识", 0.9,
                            Map.of("pendingKey", "敏感文件标识"), null)));
            when(modelGateway.stream(any(), any())).thenReturn(Flux.just("回复"));
            var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                    knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
            service.streamAnswer(actor, 1L, answerRequest(secret, null), null, false).collectList().block();
            for (boolean rewriteFailure : List.of(true, false)) {
                ragConfig.getRewrite().setEnabled(rewriteFailure);
                RuntimeException cause = new RuntimeException(secret);
                if (rewriteFailure) {
                    when(modelGateway.generate(any(), any())).thenThrow(cause);
                } else {
                    Mockito.doThrow(cause).when(embeddingService).embed(any(), any());
                }
                BusinessException error = assertThrows(BusinessException.class,
                        () -> service.retrieveRanked(actor, secret, null, false));
                assertSame(cause, error.getCause());
            }
            var providerFailure = new BusinessException(ErrorCode.USER_LLM_NOT_CONFIGURED, secret);
            Mockito.doThrow(providerFailure).when(embeddingService).embed(any(), any());
            BusinessException wrapped = assertThrows(BusinessException.class,
                    () -> service.retrieveRanked(actor, secret, null, false));
            assertEquals(providerFailure.getErrorCode(), wrapped.getErrorCode());
            assertSame(providerFailure, wrapped.getCause());
            assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED.getMessage(), wrapped.getMessage());
            assertTrue(appender.list.stream().anyMatch(event -> event.getFormattedMessage()
                    .startsWith("RAG 检索完成 userId=")));
            assertTrue(appender.list.stream().anyMatch(event -> event.getLevel() == Level.DEBUG
                    && event.getFormattedMessage().startsWith("RAG 命中 vectorId=")));
            for (var event : appender.list) {
                String rendered = event.getFormattedMessage();
                if (event.getThrowableProxy() != null) {
                    rendered += ThrowableProxyUtil.asString(event.getThrowableProxy());
                }
                assertThat(rendered)
                        .doesNotContain(secret, "敏感改写标识", "敏感文档标识", "敏感文件标识", "pendingKey");
            }
        } finally {
            ragLogger.setLevel(oldLevel);
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void 检索内部不变量错误直接传播() {
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        var defect = new IllegalStateException("内部结果不满足约束");
        when(modelGateway.generate(any(), any())).thenThrow(defect);
        assertSame(defect, assertThrows(IllegalStateException.class,
                () -> service.retrieveRanked(actor, "问题", null, false)));
        ragConfig.getRewrite().setEnabled(false);
        when(embeddingService.embed(any(), any())).thenThrow(defect);
        assertSame(defect, assertThrows(IllegalStateException.class,
                () -> service.retrieveRanked(actor, "问题", null, false)));
    }

    @Test
    void 报告检索保留私有库学习路线库阈值去重和分类偏好() {
        mockVectors(0.1f, 0.2f);
        var low = new KnowledgeRetrivalDTO(1L, 1L, 0, "低分", 0.34, null, "learning_path");
        var plain = new KnowledgeRetrivalDTO(2L, 2L, 0, "普通", 0.95, null, "technical");
        var preferred = new KnowledgeRetrivalDTO(3L, 3L, 0, "学习路径", 0.8,
                Map.of("documentTitle", "学习标题", "pendingKey", "敏感文件"), " LEARNING_PATH ");
        var duplicate = new KnowledgeRetrivalDTO(4L, 3L, 0, "重复片段", 0.7, null, "learning_path");
        when(knowledgeVectorMapper.searchBySimilarity(1L, KnowledgeScopeEnum.USER.getCode(), "[0.1,0.2]", 8))
                .thenReturn(List.of(low, plain, preferred));
        when(knowledgeVectorMapper.searchBySimilarity(null, KnowledgeScopeEnum.LEARNING_PATH.getCode(), "[0.1,0.2]", 8)).thenReturn(List.of(duplicate));
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        var hits = service.retrieveLearningPaths(actor, "学习需求");

        assertEquals(List.of(3L), hits.stream().map(KnowledgeHit::id).toList());
        assertEquals("学习标题", hits.getFirst().title());
        assertEquals("学习路径", hits.getFirst().content());
        assertEquals(0.8, hits.getFirst().reference().score());
        Mockito.verifyNoInteractions(modelGateway);
        verify(embeddingService).embed(actor, List.of("学习需求"));
    }

    @Test
    void 报告检索先截取八条且无优先分类时保留全部合格片段() {
        mockVectors(0.1f);
        List<KnowledgeRetrivalDTO> first = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            first.add(new KnowledgeRetrivalDTO((long) index, (long) index + 1, 0, "资料", 0.95 - index * 0.01, null, "technical"));
        }
        when(knowledgeVectorMapper.searchBySimilarity(1L, KnowledgeScopeEnum.USER.getCode(), "[0.1]", 8)).thenReturn(first);
        when(knowledgeVectorMapper.searchBySimilarity(null, KnowledgeScopeEnum.LEARNING_PATH.getCode(), "[0.1]", 8)).thenReturn(List.of(
                new KnowledgeRetrivalDTO(99L, 99L, 0, "学习", 0.5, null, "learning_path")));
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        assertEquals(first.stream().map(KnowledgeRetrivalDTO::id).toList(), service.retrieveLearningPaths(actor, "学习")
                .stream().map(KnowledgeHit::id).toList());
        when(knowledgeVectorMapper.searchBySimilarity(any(), any(), any(), anyInt())).thenReturn(List.of());
        assertTrue(service.retrieveLearningPaths(actor, "学习").isEmpty());
    }

    @Test
    void 历史引用重新授权并保留片段快照及重复顺序() throws Exception {
        var current = new KnowledgeReference(77L, null, null, "当前标题", null,
                "learning_path", "/knowledge-document/77/download");
        when(knowledgeDocumentMapper.selectReportReferences(1L, List.of(77L, 88L))).thenReturn(List.of(current));
        var mapper = new ObjectMapper();
        var old = mapper.readValue("""
                {"documentId":77,"chunkIndex":0,"score":0.8,"title":"user-1/private.md",
                 "snippet":"生成时的片段","metadata":{"sourceFile":"user-1/private.md","pendingKey":"秘密"}}
                """, KnowledgeReference.class);
        var invisible = new KnowledgeReference(88L, 0, 0.8, "他人标题", "他人片段", null, null);
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        var placeholder = new KnowledgeReference(77L, 1, 0.7, "文档 #77", "旧片段", null, null);
        var results = service.resolveReportReferences(actor, List.of(old, invisible, placeholder, old));

        assertEquals(3, results.size());
        assertThat(results)
                .extracting(KnowledgeReference::title)
                .containsExactly("当前标题", "当前标题", "当前标题");
        assertEquals("旧片段", results.get(1).snippet());
        assertEquals("生成时的片段", results.getFirst().snippet());
        assertEquals(current.downloadPath(), results.getFirst().downloadPath());
        assertThat(mapper.writeValueAsString(results))
                .doesNotContain("sourceFile", "pendingKey", "user-1/", "downloadPath");
        assertThrows(UnsupportedOperationException.class, () -> results.clear());
        assertTrue(service.resolveReportReferences(actor, List.of()).isEmpty());
        var failure = new IllegalStateException("数据库查询失败");
        Mockito.doThrow(failure).when(knowledgeDocumentMapper).selectReportReferences(any(), any());
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.resolveReportReferences(actor, List.of(old))));
    }

    @Test
    void 公开命中仅返回白名单且片段保留完整Unicode字符() throws Exception {
        var hit = new KnowledgeHit(1L, 2L, 0, "甲".repeat(79) + "😀乙", 0.9,
                "标题", "learning_path", null);
        var reference = hit.reference();
        assertThat(reference.snippet()).endsWith("😀…");
        String json = new ObjectMapper().writeValueAsString(hit);
        assertThat(json).doesNotContain("pendingKey", "sourceFile", "KnowledgeId");
        assertThrows(IllegalArgumentException.class,
                () -> new KnowledgeReference(-1L, 0, 0.8, null, null, null, null));
        for (double invalid : List.of(Double.NaN, Double.POSITIVE_INFINITY, 1.1, -1.1)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new KnowledgeReference(1L, 0, invalid, null, null, null, null));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new KnowledgeReference(1L, -1, 0.8, null, null, null, null));
    }

    @Test
    void 排序检索记录父子关系用户和来源白名单() {
        var captured = new AiObservations(new ObjectMapper(), true, "test", 20000);
        List<Observation.Context> stopped = recordObservations(captured);
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, captured);
        ragConfig.getRewrite().setEnabled(false);
        when(embeddingService.embed(any(), any())).thenAnswer(invocation -> {
            Observation.start("embedding-test", observationRegistry).stop();
            return List.of(new float[] {0.1f});
        });
        when(knowledgeVectorMapper.searchBySimilarity(any(), any(), any(), anyInt()))
                .thenReturn(List.of(new KnowledgeRetrivalDTO(1L, 9L, 0, "学习资料", 0.9,
                        Map.of("pendingKey", "禁止采集的元数据"), "learning_path")));
        Observation parent = Observation.createNotStarted("answer-test", observationRegistry)
                .highCardinalityKeyValue("langfuse.session.id", "conversation:12").start();
        try (Observation.Scope ignored = parent.openScope()) {
            service.retrieveRanked(actor, "test@example.com 的问题", null, false);
            assertSame(parent, observationRegistry.getCurrentObservation());
        } finally {
            parent.stop();
        }

        Observation.Context retrieval = stopped.stream()
                .filter(context -> "retrieve-knowledge".equals(context.getName())).findFirst().orElseThrow();
        assertSame(parent, retrieval.getParentObservation());
        assertEquals("retriever", retrieval.getHighCardinalityKeyValue("langfuse.observation.type").getValue());
        assertEquals("1", retrieval.getHighCardinalityKeyValue("langfuse.user.id").getValue());
        assertEquals("conversation:12", retrieval.getHighCardinalityKeyValue("langfuse.session.id").getValue());
        assertEquals("1", retrieval.getHighCardinalityKeyValue("langfuse.observation.metadata.hitCount").getValue());
        assertThat(retrieval.getHighCardinalityKeyValue("langfuse.observation.input").getValue())
                .contains("[邮箱已隐藏]").doesNotContain("test@example.com");
        String output = retrieval.getHighCardinalityKeyValue("langfuse.observation.output").getValue();
        assertThat(output).contains("documentId", "chunkIndex", "score", "学习资料")
                .doesNotContain("pendingKey", "禁止采集的元数据", "downloadPath");
        Observation.Context embedding = stopped.stream()
                .filter(context -> "embedding-test".equals(context.getName())).findFirst().orElseThrow();
        assertSame(retrieval, embedding.getParentObservation().getContextView());
        assertThat(observationRegistry.getCurrentObservation()).isNull();
    }

    @Test
    void 流式问答经过检索观测且回答在检索结束后启动() {
        List<Observation.Context> stopped = recordObservations(aiObservations);
        ragConfig.getRewrite().setEnabled(false);
        when(embeddingService.embed(any(), any())).thenAnswer(invocation -> {
            assertEquals("retrieve-knowledge", observationRegistry.getCurrentObservation().getContext().getName());
            return List.of(new float[] {0.1f});
        });
        when(knowledgeVectorMapper.searchBySimilarity(any(), any(), any(), anyInt())).thenReturn(List.of());
        when(modelGateway.stream(any(), any())).thenAnswer(invocation -> {
            assertThat(observationRegistry.getCurrentObservation()).isNull();
            assertEquals(1, stopped.size());
            return Flux.just("回复");
        });
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);

        assertEquals(List.of("回复"), service.streamAnswer(actor, 12L, answerRequest("问题", null), null, false)
                .collectList().block(Duration.ofSeconds(5)));
        assertEquals("retrieve-knowledge", stopped.getFirst().getName());
        assertThat(stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.input")).isNull();
        assertThat(stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.output")).isNull();
    }

    @Test
    void 报告检索记录空命中并在失败时关闭观测() {
        List<Observation.Context> stopped = recordObservations(aiObservations);
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations);
        mockVectors(0.1f);
        when(knowledgeVectorMapper.searchBySimilarity(any(), any(), any(), anyInt())).thenReturn(List.of());

        assertThat(service.retrieveLearningPaths(actor, "学习需求")).isEmpty();
        assertEquals("retrieve-report-knowledge", stopped.getFirst().getName());
        assertEquals("retriever", stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.type").getValue());
        assertEquals("0", stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.metadata.hitCount").getValue());

        var cause = new IllegalStateException("嵌入故障");
        Mockito.doThrow(cause).when(embeddingService).embed(any(), any());
        assertSame(cause, assertThrows(IllegalStateException.class,
                () -> service.retrieveLearningPaths(actor, "学习需求")));
        assertEquals(2, stopped.size());
        assertSame(cause, stopped.getLast().getError());
        assertThat(observationRegistry.getCurrentObservation()).isNull();
    }

    @Test
    void 检索观测保留合法的空正文() {
        var captured = new AiObservations(new ObjectMapper(), true, "test", 20000);
        List<Observation.Context> stopped = recordObservations(captured);
        ragConfig.getRewrite().setEnabled(false);
        mockVectors(0.1f);
        when(knowledgeVectorMapper.searchBySimilarity(any(), any(), any(), anyInt()))
                .thenReturn(List.of(hit(9L, 0, null)));
        var service = new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, captured);

        assertThat(service.retrieveRanked(actor, "问题", null, false).hits()).hasSize(1);
        assertThat(stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.output").getValue())
                .contains("\"content\":null");
    }

    /**
     * 注册内存观测处理器，验证真实观测生命周期且不发送外部请求。
     *
     * @param observations 当前测试使用的内容映射组件
     * @return 按结束顺序保存的观测上下文
     */
    @SuppressWarnings("unchecked")
    private List<Observation.Context> recordObservations(AiObservations observations) {
        List<Observation.Context> stopped = new CopyOnWriteArrayList<>();
        ObservationHandler<Observation.Context> handler = Mockito.mock(ObservationHandler.class);
        when(handler.supportsContext(any())).thenReturn(true);
        Mockito.doAnswer(invocation -> {
            stopped.add(invocation.getArgument(0));
            return null;
        }).when(handler).onStop(any());
        observationRegistry.observationConfig().observationFilter(observations).observationHandler(handler);
        return stopped;
    }

    private String captureContext(int budget, List<KnowledgeRetrivalDTO> hits) {
        ragConfig.getRewrite().setEnabled(false);
        ragConfig.getSearch().setContextBudget(budget);
        mockVectors(0.1f);
        when(knowledgeVectorMapper.searchBySimilarity(any(), any(), any(), anyInt())).thenReturn(hits);
        var captured = new AtomicReference<ModelRequest>();
        when(modelGateway.stream(any(), any())).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(1));
            return Flux.just("回复");
        });
        new KnowledgeRagServiceImpl(embeddingService, ragConfig,
                knowledgeDocumentMapper, knowledgeVectorMapper, modelGateway, observationRegistry, aiObservations)
                .streamAnswer(actor, 1L, answerRequest("问题", null), null, false).collectList().block();
        ModelRequest request = captured.get();
        String context = request.promptVars() == null ? "" : (String) request.promptVars().get("context");
        assertEquals(context.isEmpty() ? "system" : "knowledgebase-rag-system", request.promptName());
        return context;
    }

    private static KnowledgeRetrivalDTO hit(long documentId, int chunk, String text) {
        return new KnowledgeRetrivalDTO(documentId * 10 + chunk, documentId, chunk, text, 0.9, null, null);
    }

    private static ModelRequest answerRequest(String message, String prompt) {
        return new ModelRequest(message, prompt, null,
                List.of(new ModelHistoryMessage(ModelMessageRole.USER, "之前的任务"),
                        new ModelHistoryMessage(ModelMessageRole.ASSISTANT, "部分回复")),
                "上一轮生成失败");
    }
}
