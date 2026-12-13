package com.zdmj.integration.knowledge;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestUsers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.scripting.defaults.DefaultParameterHandler;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;

/** 使用真实 Mapper SQL 和隔离数据记录范围过滤、分页及向量检索的执行计划。 */
class KnowledgeQueryPlanIT extends IntegrationTestBase {
    @Autowired private KnowledgeDocumentMapper documents;
    private final JdbcTemplate jdbc;
    private final TestUsers users;
    private final SqlSessionFactory sessions;
    private final KnowledgeVectorMapper vectors;
    private final ObjectMapper json;

    @Autowired
    KnowledgeQueryPlanIT(DatabaseCleaner cleaner, JdbcTemplate jdbc, TestUsers users,
            SqlSessionFactory sessions, KnowledgeVectorMapper vectors, ObjectMapper json) {
        super(cleaner);
        this.jdbc = jdbc;
        this.users = users;
        this.sessions = sessions;
        this.vectors = vectors;
        this.json = json;
    }

    /** 创建两千篇文档和八千个1024维向量，验证真实选择性下的执行计划与返回数量。 */
    @Test
    void 代表性知识数据_记录真实执行计划并验证范围分页和候选数量() throws Exception {
        // 1.数据仅写入 Testcontainers，保留默认优化器和 HNSW 参数。
        var pair = users.createPair();
        long owner = pair.userA().getId();
        seedDocuments(owner, pair.userB().getId());
        String query = jdbc.queryForObject("SELECT embedding::text FROM knowledge_vectors ORDER BY id LIMIT 1", String.class);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("postgres", jdbc.queryForObject("SELECT version()", String.class));
        report.put("pgvector", jdbc.queryForObject("SELECT extversion FROM pg_extension WHERE extname='vector'", String.class));
        report.put("documents", 2000);
        report.put("vectors", 8000);
        report.put("hnswEfSearch", jdbc.queryForObject("SHOW hnsw.ef_search", String.class));

        // 2.分页查询复用生产条件与稳定排序，分别记录浅页和深页。
        String documentStatement = "com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper.pageOwned";
        Map<String, Object> pageParameters = Map.of("userId", owner);
        report.put("pageCount", explain(documentStatement, pageParameters, "count"));
        report.put("pageFirst", explain(documentStatement, pageParameters, " LIMIT 20 OFFSET 0"));
        report.put("pageDeep", explain(documentStatement, pageParameters, " LIMIT 20 OFFSET 80"));
        Page<KnowledgeDocument> page = documents.pageOwned(new Page<>(1, 20), owner);
        List<Long> first = page.getRecords().stream().map(KnowledgeDocument::getId).toList();
        List<Long> second = documents.pageOwned(new Page<>(2, 20), owner).getRecords().stream()
                .map(KnowledgeDocument::getId).toList();
        assertThat(page.getTotal()).isEqualTo(jdbc.queryForObject(
                "SELECT count(*) FROM knowledge_documents WHERE scope=1 AND user_id=?", Long.class, owner));
        assertThat(first).containsExactlyElementsOf(jdbc.queryForList(
                "SELECT id FROM knowledge_documents WHERE scope=1 AND user_id=? ORDER BY created_at DESC,id DESC LIMIT 20",
                Long.class, owner));
        assertThat(first).hasSize(20).doesNotContainAnyElementsOf(second);

        // 3.记录私有、系统、学习路径和限定文档的真实检索；独立计算可见片段数量。
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> visibleCounts = new LinkedHashMap<>();
        for (int scope : List.of(1, 2, 3)) {
            Map<String, Object> parameters = new LinkedHashMap<>();
            parameters.put("userId", owner);
            parameters.put("scope", scope);
            parameters.put("queryEmbedding", query);
            parameters.put("limit", 10);
            report.put("scope" + scope, explain("com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper.searchBySimilarity", parameters, ""));
            var hits = vectors.searchBySimilarity(owner, scope, query, 10);
            counts.put("scope" + scope, hits.size());
            int visible = jdbc.queryForObject("""
                    SELECT count(*) FROM knowledge_vectors kv JOIN knowledge_documents kd ON kd.id=kv.document_id
                    WHERE kd.scope=? AND kd.file_status=1 AND kd.embedding_status=3
                      AND ((kd.scope=1 AND kd.user_id=?) OR (kd.scope IN (2,3) AND kd.user_id IS NULL))
                    """, Integer.class, scope, owner);
            visibleCounts.put("scope" + scope, visible);
            assertThat(visible).isGreaterThanOrEqualTo(10);
            assertThat(hits.stream().map(hit -> hit.score()).toList()).isSortedAccordingTo(Comparator.reverseOrder());
            for (var hit : hits) {
                var document = jdbc.queryForMap("SELECT scope,user_id,file_status,embedding_status FROM knowledge_documents WHERE id=?", hit.documentId());
                assertThat(((Number) document.get("scope")).intValue()).isEqualTo(scope);
                assertThat(((Number) document.get("file_status")).intValue()).isEqualTo(1);
                assertThat(((Number) document.get("embedding_status")).intValue()).isEqualTo(3);
                assertThat(document.get("user_id")).isEqualTo(scope == 1 ? owner : null);
            }
        }
        List<Long> selected = jdbc.queryForList("SELECT id FROM knowledge_documents WHERE scope=1 AND user_id=? AND file_status=1 AND embedding_status=3 ORDER BY id LIMIT 3", Long.class, owner);
        Map<String, Object> selectedParameters = Map.of("userId", owner, "scope", 1,
                "queryEmbedding", query, "limit", 10, "documentIds", selected);
        report.put("selectedDocuments", explain("com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper.searchBySimilarityInDocuments", selectedParameters, ""));
        var selectedHits = vectors.searchBySimilarityInDocuments(owner, 1, selected, query, 10);
        assertThat(selectedHits).allSatisfy(hit -> assertThat(selected).contains(hit.documentId()));
        counts.put("selectedDocuments", selectedHits.size());
        report.put("returnedCounts", counts);
        report.put("visibleCounts", visibleCounts);
        Files.writeString(Path.of("target", "r16-query-plans.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(report));
        assertThat(counts).allSatisfy((name, count) -> assertThat(count).as(name + " 有足够可见片段时应返回10个候选").isEqualTo(10));
    }

    /** 生成不同范围、用户与状态的数据，向量使用确定的哈希值构造，禁止依赖随机测试结果。 */
    private void seedDocuments(long owner, long other) {
        jdbc.update("""
                INSERT INTO knowledge_documents(scope,user_id,content,title,file_status,embedding_status,chunk_count,created_at)
                SELECT CASE WHEN g<=1600 THEN 1 WHEN g<=1900 THEN 2 ELSE 3 END,
                  CASE WHEN g<=100 THEN ? WHEN g<=1600 THEN ? ELSE NULL END,
                  'plan-fixture-'||g,'查询计划文档'||g,
                  CASE WHEN g%20=0 THEN 2 ELSE 1 END,
                  CASE WHEN g%25=0 THEN 4 ELSE 3 END,4,
                  TIMESTAMP '2026-01-01' + (g%10)*INTERVAL '1 second'
                FROM generate_series(1,2000) g
                """, owner, other);
        jdbc.execute("""
                INSERT INTO knowledge_vectors(document_id,embedding,content,chunk_index)
                SELECT ((g-1)/4)+1,
                  ('['||string_agg((((('x'||substr(md5(g::text||':'||d::text),1,8))::bit(32)::bigint)%2001)-1000)::text,',' ORDER BY d)||']')::vector,
                  '查询计划片段'||g,(g-1)%4
                FROM generate_series(1,8000) g CROSS JOIN generate_series(1,1024) d GROUP BY g
                """);
        jdbc.execute("ANALYZE knowledge_documents");
        jdbc.execute("ANALYZE knowledge_vectors");
    }

    /** 从 MyBatis 取得实际动态 SQL 与参数绑定，执行只读 EXPLAIN ANALYZE 并返回 JSON。 */
    private JsonNode explain(String statementId, Map<String, Object> parameters, String suffix) throws Exception {
        MappedStatement statement = sessions.getConfiguration().getMappedStatement(statementId);
        BoundSql bound = statement.getBoundSql(parameters);
        String sql = suffix.equals("count")
                ? "SELECT count(*) FROM (" + bound.getSql() + ") AS documents"
                : bound.getSql() + suffix;
        String result = jdbc.execute((ConnectionCallback<String>) connection -> {
            try (var command = connection.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql)) {
                new DefaultParameterHandler(statement, parameters, bound).setParameters(command);
                try (var rows = command.executeQuery()) {
                    if (!rows.next()) { throw new IllegalStateException("执行计划不能为空"); }
                    return rows.getString(1);
                }
            }
        });
        return json.readTree(result).get(0);
    }
}
