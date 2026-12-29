package com.zdmj.knowledgeService.service.impl;

import com.zdmj.knowledgeService.service.EmbeddingService;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.dto.KnowledgeHit;
import com.zdmj.knowledgeService.service.KnowledgeRagService;
import com.zdmj.knowledgeService.dto.KnowledgeReference;
import com.zdmj.knowledgeService.dto.KnowledgeRetrievalResponse;
import com.zdmj.knowledgeService.config.RagConfig.Search;
import com.zdmj.knowledgeService.config.RagConfig;
import com.zdmj.knowledgeService.dto.KnowledgeRetrivalDTO;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.enums.PromptName;
import com.zdmj.modelService.dto.PromptSpec;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 负责查询改写、知识检索、资料拼接和报告来源校验，统一检索范围、排序规则及检索过程观测。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeRagServiceImpl implements KnowledgeRagService {

    private static final int REPORT_TOP_K = 8;
    private static final double REPORT_MIN_SCORE = 0.35;
    private static final Set<String> REPORT_CATEGORIES = Set.of("learning_path", "career_planning", "industry_trend");

    private static final String CONTEXT_SEPARATOR = "\n\n---\n\n";

    private final EmbeddingService embeddingService;
    private final RagConfig ragConfig;
    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final KnowledgeVectorMapper knowledgeVectorMapper;
    private final ModelGateway modelGateway;

    private final ObservationRegistry observationRegistry;
    private final AiObservations aiObservations;

    /**
     * 在当前用户与会话授权范围内读取已发布的个人文档标题。
     * @param actor 已认证操作者
     * @param ragDocumentIds 个人文档范围，null 为全部，空集合为关闭
     * @return 按文档编号升序排列的只读标题列表
     */
    @Override
    public List<String> listSearchablePersonalTitles(CurrentActor actor, List<Long> ragDocumentIds) {
        return List.copyOf(knowledgeDocumentMapper.listSearchablePersonalTitles(actor.userId(), ragDocumentIds));
    }

    /**
     * 按授权范围检索知识，按原文顺序拼接片段并限制上下文长度。
     *
     * @param actor 已认证操作者
     * @param conversationId 用于关联检索日志的会话编号
     * @param userMessage 当前用户问题
     * @param ragDocumentIds 个人文档范围，null 表示全部，空列表表示关闭
     * @param useSystemKnowledge 是否检索系统知识库
     * @return 可供回答使用的资料正文，无可用正文时返回空字符串
     */
    @Override
    public String retrieveContext(CurrentActor actor, Long conversationId, String userMessage,
            List<Long> ragDocumentIds, boolean useSystemKnowledge) {
        var ranked = retrieveRanked(actor, userMessage, ragDocumentIds, useSystemKnowledge,
                conversationId, ragConfig.getRewrite().isEnabled());
        return formatContext(actor, conversationId, ranked);
    }

    /**
     * 在会话授权范围内直接检索 Agent 提供的查询词，省去独立的模型改写。
     *
     * @param actor 已认证操作者
     * @param conversationId 用于关联检索日志的会话编号
     * @param query Agent 生成的非空白检索词
     * @param ragDocumentIds 个人文档范围，null 表示全部，空列表表示关闭
     * @param useSystemKnowledge 是否允许检索系统知识库
     * @return 预算内的资料正文，无可用正文时返回空字符串
     */
    @Override
    public String retrieveAgentContext(CurrentActor actor, Long conversationId, String query,
            List<Long> ragDocumentIds, boolean useSystemKnowledge) {
        if (!StringUtils.hasText(query) || query.length() > 4000) {
            throw new IllegalArgumentException("检索词不能为空且长度不能超过4000个字符");
        }
        var ranked = retrieveRanked(actor, query, ragDocumentIds, useSystemKnowledge, conversationId, false);
        return formatContext(actor, conversationId, ranked);
    }

    /**
     * 按统一预算整理本轮检索正文并记录实际长度。
     *
     * @param actor 已认证操作者
     * @param conversationId 本轮会话编号
     * @param ranked 授权范围内排序后的检索结果
     * @return 按原文顺序拼接并裁剪的资料正文
     */
    private String formatContext(CurrentActor actor, Long conversationId, KnowledgeRetrievalResponse ranked) {
        int budget = ragConfig.getSearch().getContextBudget();
        String context = buildContext(ranked.hits(), budget);
        log.info("RAG 上下文完成 conversationId={} userId={} contextChars={} contextBudget={}",
                conversationId, actor.userId(), context.length(), budget);
        return context;
    }

    /**
     * 追踪知识检索全过程，并记录实际返回给生成流程的命中结果。
     *
     * @param actor              已认证操作者
     * @param userMessage        用户问题或 Agent 检索词
     * @param ragDocumentIds     私有文档范围，空列表关闭私有检索，null 表示全部
     * @param useSystemKnowledge 是否检索系统知识库
     * @param conversationId     会话编号，独立检索时允许为空
     * @param rewriteEnabled     本次检索是否启用模型改写
     * @return 经过排序和数量限制的检索结果
     */
    private KnowledgeRetrievalResponse retrieveRanked(
            CurrentActor actor,
            String userMessage,
            List<Long> ragDocumentIds,
            boolean useSystemKnowledge,
            Long conversationId,
            boolean rewriteEnabled) {
        Observation observation = aiObservations.create(
                observationRegistry,
                "retrieve-knowledge",
                "retriever",
                actor,
                userMessage);

        return observation.observe(() -> {
            long started = System.nanoTime();
            try {
                KnowledgeRetrievalResponse result = search(actor, userMessage, ragDocumentIds,
                        useSystemKnowledge, rewriteEnabled);
                log.info(
                        "RAG 检索完成 userId={} conversationId={} userKnowledge={} systemKnowledge={} rewriteUsed={} topK={} hitCount={} elapsedMs={}",
                        actor.userId(), conversationId, ragDocumentIds == null || !ragDocumentIds.isEmpty(),
                        useSystemKnowledge, result.rewriteUsed(), result.topK(), result.hits().size(),
                        (System.nanoTime() - started) / 1_000_000);
                for (KnowledgeHit hit : result.hits()) {
                    log.debug("RAG 命中 vectorId={} documentId={} chunkIndex={} score={}",
                            hit.id(), hit.documentId(), hit.chunkIndex(), hit.score());
                }
                recordRetrievedHits(observation, result.hits());
                return result;
            } catch (RuntimeException exception) {
                log.error("RAG 检索失败 conversationId={} errorType={} elapsedMs={}",
                        conversationId, exception.getClass().getName(), (System.nanoTime() - started) / 1_000_000);
                throw exception;
            }
        });
    }

    /**
     * 为独立检索入口提供与知识问答相同的排序结果及观测信息。
     *
     * @param actor              已认证操作者，包含用户编号
     * @param userMessage        用户问题
     * @param ragDocumentIds     私有文档范围，空列表关闭私有检索，null 表示全部
     * @param useSystemKnowledge 是否检索系统知识库
     * @return 知识检索响应
     */
    @Override
    public KnowledgeRetrievalResponse retrieveRanked(CurrentActor actor, String userMessage,
            List<Long> ragDocumentIds,
            boolean useSystemKnowledge) {
        return retrieveRanked(actor, userMessage, ragDocumentIds, useSystemKnowledge,
                null, ragConfig.getRewrite().isEnabled());
    }

    /**
     * 根据可用资料范围生成查询向量，合并原问题和改写问题的命中。
     * @param actor 已认证操作者
     * @param userMessage 用户问题或 Agent 检索词
     * @param ragDocumentIds 个人文档编号，空列表关闭个人检索，null 表示全部
     * @param useSystemKnowledge 是否包含系统通用资料
     * @param rewriteEnabled 是否在有可用资料时调用模型改写查询
     * @return 经过授权范围过滤和排序的检索结果
     */
    private KnowledgeRetrievalResponse search(CurrentActor actor, String userMessage, List<Long> ragDocumentIds,
            boolean useSystemKnowledge, boolean rewriteEnabled) {
        Long userId = actor.userId();

        // 1.按问题长度选择候选数量和最低分数
        String query = userMessage == null ? "" : userMessage.trim().replaceAll("\\s+", " ");
        Search search = ragConfig.getSearch();
        int topK = resolveTopK(query.length(), search);
        double minScore = query.length() <= search.getShortQueryLength()
                ? search.getMinScoreShort()
                : search.getMinScoreDefault();

        // 2.只查询已授权且有可用文档的资料库
        List<Integer> scopes = ragDocumentIds != null && ragDocumentIds.isEmpty() && !useSystemKnowledge
                ? List.of()
                : knowledgeDocumentMapper.availableScopes(userId, ragDocumentIds,
                        useSystemKnowledge ? KnowledgeScopeEnum.SYSTEM.getCode() : null);
        if (scopes.isEmpty()) {
            return new KnowledgeRetrievalResponse(query, query, topK, minScore, false, List.of());
        }

        // 3.原问题和改写问题相同时只提交一次
        String rewritten = rewriteEnabled && StringUtils.hasText(query) ? rewriteQuery(actor, query) : query;
        boolean dualPath = !query.equals(rewritten);

        List<String> queries = dualPath ? List.of(query, rewritten) : List.of(query);
        List<float[]> vectors;
        try (var scope = aiObservations.openEmbeddingScope(observationRegistry)) {
            vectors = embedQueries(queries);
        }

        // 4.保留每个问题在各资料库中的候选，再按片段去重排序
        List<KnowledgeRetrivalDTO> combined = new ArrayList<>();
        for (float[] vector : vectors) {
            String value = KnowledgeEmbeddingService.toVector(vector);
            if (scopes.contains(KnowledgeScopeEnum.USER.getCode())) {
                addAnnHits(combined, userId, KnowledgeScopeEnum.USER, ragDocumentIds, value, topK, minScore);
            }
            if (scopes.contains(KnowledgeScopeEnum.SYSTEM.getCode())) {
                addAnnHits(combined, null, KnowledgeScopeEnum.SYSTEM, null, value, topK, minScore);
            }
        }
        return new KnowledgeRetrievalResponse(query, rewritten, topK, minScore, dualPath,
                mergeAndSort(combined, topK).stream().map(this::publicHit).toList());
    }

    /**
     * 检索报告所需资料，记录检索过程和经过范围过滤的来源快照。
     *
     * @param actor 已认证操作者
     * @param query 报告模块构造的检索文本
     * @return 最多八条已授权命中，检索故障立即传播
     */
    @Override
    public List<KnowledgeHit> retrieveLearningPaths(CurrentActor actor, String query) {
        Objects.requireNonNull(actor, "操作者不能为空");
        Observation observation = aiObservations.create(
                observationRegistry, "retrieve-report-knowledge", "retriever", actor, query);
        return observation.observe(() -> {
            List<KnowledgeHit> result = searchLearningPaths(actor, query);
            recordRetrievedHits(observation, result);
            return result;
        });
    }

    /**
     * 记录检索命中数量及来源白名单，正文采集由公共观测配置控制。
     *
     * @param observation 当前检索观测
     * @param hits 已完成范围过滤和排序的命中
     */
    private void recordRetrievedHits(Observation observation, List<KnowledgeHit> hits) {
        // 1.记录命中数量，无命中属于有效检索结果。
        observation.highCardinalityKeyValue(
                "langfuse.observation.metadata.hitCount", Integer.toString(hits.size()));
        // 2.只传递检索来源和正文，保留合法的可选字段值，不输出原始元数据。
        aiObservations.output(observation.getContext(), hits.stream().map(hit -> {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("id", hit.id());
            snapshot.put("documentId", hit.documentId());
            snapshot.put("chunkIndex", hit.chunkIndex());
            snapshot.put("score", hit.score());
            snapshot.put("content", hit.content());
            return snapshot;
        }).toList());
    }

    /**
     * 检索本人私有资料及学习路线资料；合并截取后执行分类偏好，远程调用位于事务外。
     *
     * @param actor 已认证操作者
     * @param query 报告模块构造的检索文本
     * @return 最多八条已授权命中；检索故障立即传播
     */
    private List<KnowledgeHit> searchLearningPaths(CurrentActor actor, String query) {
        long started = System.nanoTime();
        try {
            List<Integer> scopes = knowledgeDocumentMapper.availableScopes(actor.userId(), null,
                    KnowledgeScopeEnum.LEARNING_PATH.getCode());
            if (scopes.isEmpty() || !StringUtils.hasText(query)) {
                return List.of();
            }
            String vector = KnowledgeEmbeddingService.toVector(embedQueries(List.of(query)).getFirst());
            List<KnowledgeRetrivalDTO> combined = new ArrayList<>();
            if (scopes.contains(KnowledgeScopeEnum.USER.getCode())) {
                addAnnHits(combined, actor.userId(), KnowledgeScopeEnum.USER,
                        null, vector, REPORT_TOP_K, REPORT_MIN_SCORE);
            }
            if (scopes.contains(KnowledgeScopeEnum.LEARNING_PATH.getCode())) {
                addAnnHits(combined, null, KnowledgeScopeEnum.LEARNING_PATH, null,
                        vector, REPORT_TOP_K, REPORT_MIN_SCORE);
            }
            List<KnowledgeRetrivalDTO> qualified = mergeAndSort(combined, REPORT_TOP_K);
            List<KnowledgeRetrivalDTO> preferred = qualified.stream()
                    .filter(hit -> hit.docCategory() != null
                            && REPORT_CATEGORIES.contains(hit.docCategory().trim().toLowerCase(Locale.ROOT)))
                    .toList();
            List<KnowledgeHit> result = (preferred.isEmpty() ? qualified : preferred).stream()
                    .map(this::publicHit).toList();
            log.info("报告知识检索完成 userId={} hitCount={} elapsedMs={}",
                    actor.userId(), result.size(), (System.nanoTime() - started) / 1_000_000);
            return result;
        } catch (RuntimeException exception) {
            log.error("报告知识检索失败 errorType={} elapsedMs={}",
                    exception.getClass().getName(), (System.nanoTime() - started) / 1_000_000);
            throw exception;
        }
    }

    /**
     * 重新核对来源可见范围；片段和得分保留生成快照，标题及分类缺省时取授权文档。
     *
     * @param actor     已认证操作者
     * @param snapshots 已解析并校验的历史来源
     * @return 按原顺序返回可见引用，缺失或越权文档不参与展示；数据库异常直接传播
     */
    @Override
    public List<KnowledgeReference> resolveReportReferences(CurrentActor actor, List<KnowledgeReference> snapshots) {
        Objects.requireNonNull(actor, "操作者不能为空");
        if (snapshots.isEmpty()) {
            return List.of();
        }
        Map<Long, KnowledgeReference> visible = knowledgeDocumentMapper.selectReportReferences(actor.userId(),
                snapshots.stream().map(KnowledgeReference::documentId).distinct().toList())
                .stream().collect(Collectors.toMap(KnowledgeReference::documentId, reference -> reference));
        List<KnowledgeReference> result = new ArrayList<>();
        for (KnowledgeReference snapshot : snapshots) {
            KnowledgeReference current = visible.get(snapshot.documentId());
            if (current == null) {
                continue;
            }
            String title = snapshot.title();
            if (!StringUtils.hasText(title) || title.matches("文档\\s*#\\d+")
                    || title.matches("(?s).*(?:user-\\d+/|[/\\\\]|pendingKey|retiredFile).*")) {
                title = displayTitle(current.title(), current.documentId());
            }
            result.add(new KnowledgeReference(snapshot.documentId(), snapshot.chunkIndex(), snapshot.score(),
                    title, snapshot.snippet(),
                    snapshot.docCategory() == null ? current.docCategory() : snapshot.docCategory(),
                    current.downloadPath()));
        }
        return List.copyOf(result);
    }

    private KnowledgeHit publicHit(KnowledgeRetrivalDTO hit) {
        Map<String, Object> metadata = hit.metadata() == null ? Map.of() : hit.metadata();
        String title = metadata.get("documentTitle") instanceof String text ? text : null;
        String source = metadata.get("source") instanceof String text ? text : null;
        String downloadPath = ("/knowledge-document/" + hit.documentId() + "/download").equals(source) ? source : null;
        return new KnowledgeHit(hit.id(), hit.documentId(), hit.chunkIndex(), hit.content(), hit.score(),
                displayTitle(title, hit.documentId()), hit.docCategory(), downloadPath);
    }

    private static String displayTitle(String title, Long documentId) {
        return StringUtils.hasText(title) ? title.trim() : "知识文档 #" + documentId;
    }

    /** 按句长选 topK / minScore */
    private int resolveTopK(int queryLen, Search search) {
        if (queryLen <= search.getShortQueryLength()) {
            return search.getTopkShort();
        }
        if (queryLen <= search.getMediumQueryLength()) {
            return search.getTopkMedium();
        }
        return search.getTopkLong();
    }

    /**
     * 把用户问题改写成更可检索的单句。改写失败或没有返回文本时终止本次检索。
     *
     * @param actor   已认证操作者，包含用户编号
     * @param rawText 原始问题，调用前已确认为非空
     * @return 改写后的问题
     */
    private String rewriteQuery(CurrentActor actor, String rawText) {
        String queryText;
        try {
            queryText = modelGateway.generate(
                    actor,
                    new ModelRequest(rawText, PromptSpec.of(PromptName.KNOWLEDGEBASE_QUERY_REWRITE.key())));
        } catch (BusinessException exception) {
            throw new BusinessException(exception.getErrorCode(), exception.getErrorCode().getMessage(), exception);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            log.error("RAG 外部调用失败 stage=rewrite errorType={}", exception.getClass().getName());
            throw new BusinessException(ErrorCode.KNOWLEDGE_RETRIEVAL_FAILED, exception);
        }
        if (!StringUtils.hasText(queryText)) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_RETRIEVAL_FAILED, "查询改写没有返回可用文本");
        }
        return queryText.trim();
    }

    /**
     * 批量生成查询向量，统一传播外部调用故障。
     * @param queries 原问题及不同的改写问题
     * @return 与输入顺序一致的查询向量
     */
    private List<float[]> embedQueries(List<String> queries) {
        List<float[]> vectors;
        try {
            vectors = embeddingService.embed(queries);
        } catch (BusinessException exception) {
            throw new BusinessException(exception.getErrorCode(), exception.getErrorCode().getMessage(), exception);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            log.error("RAG 外部调用失败 stage=embedding errorType={}", exception.getClass().getName());
            throw new BusinessException(ErrorCode.KNOWLEDGE_RETRIEVAL_FAILED, exception);
        }
        if (vectors.stream().anyMatch(vector -> vector == null || vector.length == 0)) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_RETRIEVAL_FAILED, "查询向量生成失败");
        }
        return vectors;
    }

    /**
     * 按授权范围检索近邻片段，追加达到最低分数的候选，无返回值。
     * @param out 用于合并候选的列表
     * @param ownerUserId 个人文档所属用户，公共范围为空
     * @param scope 已确认存在可用文档的检索范围
     * @param ragDocumentIds 指定的非空文档编号列表，null 表示该范围内全部文档
     * @param vecString 查询向量字面量
     * @param topK 候选数量上限
     * @param minScore 最低相似度
     */
    private void addAnnHits(List<KnowledgeRetrivalDTO> out, Long ownerUserId, KnowledgeScopeEnum scope,
            List<Long> ragDocumentIds, String vecString, int topK, double minScore) {
        // 1.指定个人文档时将检索限定在所选范围内
        List<KnowledgeRetrivalDTO> raw;
        if (ragDocumentIds == null) {
            raw = knowledgeVectorMapper.searchBySimilarity(ownerUserId, scope.getCode(), vecString, topK);
        } else {
            raw = knowledgeVectorMapper.searchBySimilarityInDocuments(
                    ownerUserId, scope.getCode(), ragDocumentIds, vecString, topK);
        }
        // 2.按最低分数过滤近邻候选
        for (KnowledgeRetrivalDTO hit : raw) {
            if (hit.score() != null && hit.score() >= minScore) {
                out.add(hit);
            }
        }
    }

    /** 按 documentId-chunkIndex 去重，同块留更高分，按 score 降序后截断 topK。 */
    private List<KnowledgeRetrivalDTO> mergeAndSort(List<KnowledgeRetrivalDTO> list, int topK) {
        // --- 1. 同 documentId+chunkIndex 留更高分 ---
        Map<String, KnowledgeRetrivalDTO> map = new LinkedHashMap<>();
        for (KnowledgeRetrivalDTO item : list) {
            String key = (item.documentId() == null ? "" : item.documentId().toString()) + "-" +
                    (item.chunkIndex() == null ? "" : item.chunkIndex().toString());
            KnowledgeRetrivalDTO old = map.get(key);
            if (old == null
                    || (item.score() != null && old.score() != null && item.score() > old.score())) {
                map.put(key, item);
            }
        }
        // --- 2. score 降序，截断为 topK ---
        List<KnowledgeRetrivalDTO> sorted = map.values().stream()
                .sorted(Comparator.comparing(
                        KnowledgeRetrivalDTO::score,
                        Comparator.nullsLast(Double::compare))
                        .reversed())
                .collect(Collectors.toList());
        if (sorted.size() <= topK) {
            return sorted;
        }
        return new ArrayList<>(sorted.subList(0, topK));
    }

    /**
     * 过滤空块并按原文顺序拼接资料，所有输出共同占用 UTF-16 预算，截断保留完整代理对。
     *
     * @param list   排序层选出的命中
     * @param budget 正数资料预算，包含正文、分隔符及省略号
     * @return 长度不超过预算的上下文，没有可容纳正文时为空
     */
    private String buildContext(List<KnowledgeHit> list, int budget) {
        if (budget <= 0) {
            throw new IllegalArgumentException("资料上下文预算必须为正数");
        }
        List<KnowledgeHit> nonEmpty = list.stream()
                .filter(item -> item.content() != null && !item.content().trim().isEmpty())
                .sorted(Comparator.comparing(KnowledgeHit::documentId, Comparator.nullsLast(Long::compareTo))
                        .thenComparing(KnowledgeHit::chunkIndex, Comparator.nullsLast(Integer::compareTo)))
                .toList();
        StringBuilder context = new StringBuilder();
        int perChunkCeiling = Math.max(512, budget / Math.max(1, nonEmpty.size()));
        for (KnowledgeHit item : nonEmpty) {
            String separator = context.isEmpty() ? "" : CONTEXT_SEPARATOR;
            int available = Math.min(perChunkCeiling, budget - context.length() - separator.length());
            if (available <= 0) {
                break;
            }
            String body = item.content().trim();
            boolean truncated = body.length() > available;
            int end = truncated ? available - 1 : body.length();
            if (end > 0 && end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))
                    && Character.isLowSurrogate(body.charAt(end))) {
                end--;
            }
            if (end <= 0) {
                break;
            }
            context.append(separator).append(body, 0, end);
            if (truncated) {
                context.append('…');
            }
        }
        return context.toString();
    }
}
