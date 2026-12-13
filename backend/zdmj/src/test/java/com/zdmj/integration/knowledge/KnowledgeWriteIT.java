package com.zdmj.integration.knowledge;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.MutableClock;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.postgresql.util.PSQLException;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TextSplitter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

/** 验证文档归属、时间和覆盖向量事务，故障仅注入隔离数据库调用。 */
@AutoConfigureMockMvc
class KnowledgeWriteIT extends IntegrationTestBase {
    @Autowired private TestUsers users;
    @Autowired private TestJwt jwt;
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SqlSessionTemplate sessions;
    @Autowired private MutableClock clock;
    @Autowired private KnowledgeEmbeddingService embedding;
    @MockitoSpyBean private KnowledgeVectorMapper vectors;
    @MockitoSpyBean private TextSplitter splitter;

    @Autowired
    KnowledgeWriteIT(DatabaseCleaner cleaner) { super(cleaner); }

    @Test
    void 上传登记本人私有文档并使用应用时间() throws Exception {
        var user = users.createPair().userA();
        String token = jwt.authorize(user);
        clock.setInstant(Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.SECONDS));
        var expectedTime = Timestamp.valueOf(LocalDateTime.now(clock));
        long document = upload(token, "知识内容");
        assertThat(jdbc.queryForMap("SELECT user_id,scope,created_at,updated_at FROM knowledge_documents WHERE id=?", document))
                .containsEntry("user_id", user.getId()).containsEntry("scope", KnowledgeScopeEnum.USER.getCode())
                .containsEntry("created_at", expectedTime).containsEntry("updated_at", expectedTime);
    }

    @Test
    void 当前结构约束文档归属来源唯一性和片段关联() {
        var pair = users.createPair();
        int userScope = KnowledgeScopeEnum.USER.getCode(), systemScope = KnowledgeScopeEnum.SYSTEM.getCode();
        int learningScope = KnowledgeScopeEnum.LEARNING_PATH.getCode();
        String insert = "INSERT INTO knowledge_documents(scope,user_id,content) VALUES(?,?,?)";
        for (Object[] invalid : new Object[][]{{userScope, null}, {userScope, 0L},
                {systemScope, pair.userA().getId()}, {learningScope, pair.userA().getId()}, {4, null}}) {
            assertThatThrownBy(() -> jdbc.update(insert, invalid[0], invalid[1], "invalid"))
                    .hasMessageContaining("ck_knowledge_documents_scope_owner");
        }
        jdbc.update(insert, userScope, pair.userA().getId(), "same");
        jdbc.update(insert, userScope, pair.userB().getId(), "same");
        jdbc.update(insert, systemScope, null, "same");
        jdbc.update(insert, learningScope, null, "same");
        assertThatThrownBy(() -> jdbc.update(insert, userScope, pair.userA().getId(), "same"))
                .hasMessageContaining("uk_knowledge_documents_user_content");
        assertThatThrownBy(() -> jdbc.update(insert, systemScope, null, "same"))
                .hasMessageContaining("uk_knowledge_documents_system_content");
        long document = jdbc.queryForObject("SELECT id FROM knowledge_documents WHERE user_id=?", Long.class, pair.userA().getId());
        jdbc.update("INSERT INTO knowledge_vectors(document_id,chunk_index,embedding) VALUES(?,0,?::vector)",
                document, "[1," + "0,".repeat(1022) + "0]");
        assertThatThrownBy(() -> jdbc.update("UPDATE knowledge_vectors SET chunk_index=-1"))
                .hasMessageContaining("ck_knowledge_vectors_chunk_index");
        assertThatThrownBy(() -> jdbc.update("UPDATE knowledge_vectors SET document_id=NULL"))
                .hasMessageContaining("document_id");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO knowledge_vectors(document_id,chunk_index,embedding) SELECT document_id,chunk_index,embedding FROM knowledge_vectors"))
                .hasMessageContaining("uk_knowledge_vectors_document_chunk");
        assertThat(jdbc.queryForList("SELECT tablename||':'||count(*) FROM pg_indexes WHERE schemaname='public' AND tablename IN ('knowledge_documents','knowledge_vectors') GROUP BY tablename ORDER BY tablename", String.class))
                .containsExactly("knowledge_documents:5", "knowledge_vectors:3");
    }

    @Test
    void 删除来源类型迁移_保留文档和向量并允许重复执行() throws Exception {
        var user = users.createPair().userA();
        long document = upload(jwt.authorize(user), "迁移保留的知识内容");
        String documentBefore = jdbc.queryForObject(
                "SELECT to_jsonb(d)::text FROM knowledge_documents d WHERE id=?", String.class, document);
        var vectorsBefore = jdbc.queryForList(
                "SELECT to_jsonb(v)::text FROM knowledge_vectors v WHERE document_id=? ORDER BY id", String.class, document);
        jdbc.execute("ALTER TABLE knowledge_documents ADD COLUMN type SMALLINT NOT NULL DEFAULT 1");
        String migration = Files.readString(Path.of(System.getProperty("zdmj.repo.root"),
                "sql/migrations/20261211_drop_knowledge_document_type.sql"));
        jdbc.execute(migration);
        jdbc.execute(migration);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema='public' AND table_name='knowledge_documents' AND column_name='type'
                """, Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT to_jsonb(d)::text FROM knowledge_documents d WHERE id=?",
                String.class, document)).isEqualTo(documentBefore);
        assertThat(jdbc.queryForList("SELECT to_jsonb(v)::text FROM knowledge_vectors v WHERE document_id=? ORDER BY id",
                String.class, document)).containsExactlyElementsOf(vectorsBefore);
    }

    @Test
    void 数据库结构脚本只包含结构操作() throws Exception {
        var directory = Path.of(System.getProperty("zdmj.repo.root"), "sql/migrations");
        try (var paths = Files.walk(directory)) {
            for (var path : paths.filter(file -> file.toString().endsWith(".sql")).toList()) {
                String sql = Files.readString(path).replaceAll("(?m)--[^\\r\\n]*", "");
                assertThat(sql).as("结构脚本 %s", path.getFileName())
                        .doesNotContainPattern("(?i)\\b(UPDATE|INSERT|DELETE|MERGE|COPY|TRUNCATE)\\b");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, -1})
    void 实际插入后返回异常数量_覆盖事务回滚且旧向量和完成信息保留(int count) throws Exception {
        var user = users.createPair().userA();
        long document = upload(jwt.authorize(user), "保留旧向量的知识内容");
        var oldVectors = vectorRows(document);
        var oldInfo = completedInfo(document);
        doAnswer(invocation -> {
            sessions.getMapper(KnowledgeVectorMapper.class).batchInsert(invocation.getArgument(0));
            return count;
        }).when(vectors).batchInsert(anyList());
        assertThatThrownBy(() -> embedding.embed(new CurrentActor(user.getId()), document, fileKey(document)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("向量写入数量");
        assertThat(vectorRows(document)).isEqualTo(oldVectors);
        assertThat(completedInfo(document)).isEqualTo(oldInfo);
        assertThat(jdbc.queryForObject("SELECT embedding_status FROM knowledge_documents WHERE id=?", Integer.class, document)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT file_status FROM knowledge_documents WHERE id=?", Integer.class, document)).isEqualTo(1);
    }

    @Test
    void 向量插入数据库失败_覆盖事务回滚并保留数据库原始原因() throws Exception {
        var user = users.createPair().userA();
        long document = upload(jwt.authorize(user), "数据库错误保留旧向量");
        var old = vectorRows(document);
        doAnswer(invocation -> {
            List<KnowledgeVector> rows = invocation.getArgument(0);
            rows.getFirst().setEmbedding("[1]");
            return sessions.getMapper(KnowledgeVectorMapper.class).batchInsert(rows);
        }).when(vectors).batchInsert(anyList());
        assertThatThrownBy(() -> embedding.embed(new CurrentActor(user.getId()), document, fileKey(document)))
                .hasRootCauseInstanceOf(PSQLException.class);
        assertThat(vectorRows(document)).isEqualTo(old);
        assertThat(jdbc.queryForObject("SELECT embedding_status FROM knowledge_documents WHERE id=?", Integer.class, document)).isEqualTo(4);
    }

    @Test
    void 第二批片段实际插入后数量异常时回滚全部批次和旧片段删除() throws Exception {
        var user = users.createPair().userA();
        long document = upload(jwt.authorize(user), "保留原有片段");
        var oldVectors = vectorRows(document);
        var oldInfo = completedInfo(document);
        var chunks = IntStream.range(0, 501)
                .mapToObj(index -> new Document("新片段" + index)).toList();
        doReturn(chunks).when(splitter).apply(anyList());
        List<Integer> sizes = new ArrayList<>();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            List<KnowledgeVector> rows = invocation.getArgument(0);
            sizes.add(rows.size());
            int inserted = sessions.getMapper(KnowledgeVectorMapper.class).batchInsert(rows);
            return sizes.size() == 2 ? 0 : inserted;
        }).when(vectors).batchInsert(anyList());

        assertThatThrownBy(() -> embedding.embed(new CurrentActor(user.getId()), document, fileKey(document)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("向量写入数量");

        assertThat(sizes).containsExactly(500, 1);
        assertThat(vectorRows(document)).isEqualTo(oldVectors);
        assertThat(completedInfo(document)).isEqualTo(oldInfo);
        assertThat(jdbc.queryForMap("SELECT embedding_status,file_status FROM knowledge_documents WHERE id=?", document))
                .containsEntry("embedding_status", 4).containsEntry("file_status", 1);
    }

    @Test
    void 向量化完成时间_使用保存阶段的应用时间() throws Exception {
        var user = users.createPair().userA();
        long document = upload(jwt.authorize(user), "应用时间测试");
        Instant completed = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.SECONDS);
        doAnswer(invocation -> {
            clock.setInstant(completed);
            return sessions.getMapper(KnowledgeVectorMapper.class).batchInsert(invocation.getArgument(0));
        }).when(vectors).batchInsert(anyList());
        embedding.embed(new CurrentActor(user.getId()), document, fileKey(document));
        var time = Timestamp.valueOf(LocalDateTime.ofInstant(completed, clock.getZone()));
        assertThat(jdbc.queryForMap("SELECT last_embedded_at,updated_at FROM knowledge_documents WHERE id=?", document))
                .containsEntry("last_embedded_at", time).containsEntry("updated_at", time);
    }

    /**
     * 读取本次测试预期处理的原文件标识。
     * @param id 文档编号
     * @return 当前原文件的服务器标识
     */
    private String fileKey(long id) {
        return jdbc.queryForObject("SELECT content FROM knowledge_documents WHERE id=?", String.class, id);
    }

    private long upload(String token, String text) throws Exception {
        long id = ApiClient.dataId(mvc.perform(multipart(ApiClient.PREFIX + "/knowledge-document")
                .file(new MockMultipartFile("file", "test.md", "text/markdown", text.getBytes(StandardCharsets.UTF_8)))
                .param("title", "文档")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andReturn());
        ApiClient.requireOk(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                ApiClient.PREFIX + "/knowledge-document/" + id + "/embedding")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andReturn());
        return id;
    }

    private List<Map<String,Object>> vectorRows(long document) {
        return jdbc.queryForList("SELECT id,content,embedding::text FROM knowledge_vectors WHERE document_id=? ORDER BY id", document);
    }

    private Map<String,Object> completedInfo(long document) {
        return jdbc.queryForMap("SELECT chunk_count,last_embedded_at FROM knowledge_documents WHERE id=?", document);
    }
}
