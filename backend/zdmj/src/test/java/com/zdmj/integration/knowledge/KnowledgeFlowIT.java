package com.zdmj.integration.knowledge;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;

import com.jayway.jsonpath.JsonPath;
import com.zdmj.knowledgeService.service.EmbeddingService;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.service.KnowledgeFileStorageService;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.service.KnowledgeDocumentService;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import com.zdmj.knowledgeService.service.impl.KnowledgeDocumentServiceImpl;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.ExternalAiStubConfig;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestContainers;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import com.zdmj.userAuthService.entity.User;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import ch.qos.logback.classic.Logger;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

@AutoConfigureMockMvc
class KnowledgeFlowIT extends IntegrationTestBase {

    private final ApiClient api;
    private final MockMvc mockMvc;
    private final TestUsers testUsers;
    private final TestJwt testJwt;
    private final JdbcTemplate jdbcTemplate;
    private final KnowledgeEmbeddingService knowledgeEmbeddingService;

    @Autowired
    KnowledgeFlowIT(DatabaseCleaner databaseCleaner, MockMvc mockMvc, TestUsers testUsers,
            TestJwt testJwt, JdbcTemplate jdbcTemplate, KnowledgeEmbeddingService knowledgeEmbeddingService) {
        super(databaseCleaner);
        this.api = new ApiClient(mockMvc);
        this.mockMvc = mockMvc;
        this.testUsers = testUsers;
        this.testJwt = testJwt;
        this.jdbcTemplate = jdbcTemplate;
        this.knowledgeEmbeddingService = knowledgeEmbeddingService;
    }

    @Test
    void 检索请求拒绝隐式类型转换且日志不回显输入() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        var root = (Logger) LoggerFactory.getLogger(ROOT_LOGGER_NAME);
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        root.addAppender(appender);
        try {
            var invalidId = api.post(token, "/knowledge/retrievals",
                    """
                    {"query":"敏感检索问题标识","ragDocumentIds":[1,"private-input"]}
                    """);
            ApiClient.assertProblem(invalidId, 400, 1001);
            assertThat(invalidId.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .contains("请求参数类型或格式错误")
                    .doesNotContain("敏感检索问题标识", "private-input");
            for (String ids : List.of("[1.9]", "[1.0]", "[1e0]", "[\"2\"]", "[-1]", "[0]", "[null]",
                    "[9223372036854775808]", "[true]", "{}", "1")) {
                ApiClient.assertProblem(api.post(token, "/knowledge/retrievals",
                        "{\"query\":\"敏感检索问题标识\",\"ragDocumentIds\":" + ids + "}"), 400, 1001);
            }
            for (String flag : List.of("\"true\"", "\"false\"", "0", "1", "[]", "{}")) {
                ApiClient.assertProblem(api.post(token, "/knowledge/retrievals",
                        "{\"query\":\"敏感检索问题标识\",\"useSystemKnowledge\":" + flag + "}"), 400, 1001);
            }
            for (String query : List.of("1", "true", "[]", "{}", "null", "\" \"", "\"" + "问".repeat(4001) + "\"")) {
                ApiClient.assertProblem(api.post(token, "/knowledge/retrievals", "{\"query\":" + query + "}"), 400, 1001);
            }
            for (String json : List.of("{}", "[]", "null", "{\"query\":\"敏感检索问题标识")) {
                ApiClient.assertProblem(api.post(token, "/knowledge/retrievals", json), 400, 1001);
            }
            assertThat(ExternalAiStubConfig.modelTransactionObservations()).isEmpty();
            Mockito.verifyNoInteractions(embedding);
            uploadId(token, "available.md", "有效资料正文");
            Mockito.doThrow(new RuntimeException("敏感检索问题标识"))
                    .when(embedding).embed(ArgumentMatchers.anyList());
            ApiClient.assertProblem(api.post(token, "/knowledge/retrievals",
                    "{\"query\":\"敏感检索问题标识\",\"ragDocumentIds\":null}"), 400, 8015);
            for (var event : appender.list) {
                String rendered = event.getFormattedMessage();
                if (event.getThrowableProxy() != null) {
                    rendered += ThrowableProxyUtil.asString(event.getThrowableProxy());
                }
                assertThat(rendered).doesNotContain("敏感检索问题标识");
            }
        } finally {
            root.detachAppender(appender);
            appender.stop();
            Mockito.reset(embedding);
        }
    }

    @Test
    void 授权范围没有可用资料时不调用改写和嵌入模型() throws Exception {
        var pair = testUsers.createPair();
        String token = testJwt.authorize(pair.userA());
        long foreign = uploadId(testJwt.authorize(pair.userB()), "other.md", "其他人的文档");
        long failed = uploadId(token, "failed.md", "无法检索的文档");
        jdbcTemplate.update("UPDATE knowledge_documents SET embedding_status=4 WHERE id=?", failed);
        Mockito.clearInvocations(embedding, modelGateway);
        for (String ids : List.of("null", "[]", "[" + foreign + "]", "[" + failed + "]")) {
            String result = ApiClient.requireOk(api.post(token, "/knowledge/retrievals",
                    """
                    {"query":"职业规划","ragDocumentIds":%s,"useSystemKnowledge":true}
                    """.formatted(ids)));
            assertThat(JsonPath.<Integer>read(result, "$.data.hits.length()")).isZero();
        }
        Mockito.verifyNoInteractions(embedding, modelGateway);
    }

    @Test
    void 知识库检索_创建文档并写入固定向量_归属正确且范围过滤只命中指定文档() throws Exception {
        User user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);

        long alphaId = uploadId(token, "alpha.md", "固定知识片段甲");
        long betaId = uploadId(token, "beta.md", "固定知识片段乙");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT user_id FROM knowledge_documents WHERE id = ?", Long.class, alphaId)).isEqualTo(user.getId());

        knowledgeEmbeddingService.embed(new CurrentActor(user.getId()), alphaId, fileKey(alphaId));
        knowledgeEmbeddingService.embed(new CurrentActor(user.getId()), betaId, fileKey(betaId));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM knowledge_vectors v JOIN knowledge_documents d ON d.id=v.document_id WHERE v.document_id = ? AND d.scope=? AND d.user_id = ?",
                Integer.class, alphaId, KnowledgeScopeEnum.USER.getCode(), user.getId())).isPositive();

        jdbcTemplate.update("""
                UPDATE knowledge_documents SET metadata = metadata || '{"docCategory":"learning"}'::jsonb
                WHERE id = ?
                """, alphaId);

        String scoped = ApiClient.requireOk(api.post(token, "/knowledge/retrievals", """
                {"query":"检索甲","ragDocumentIds":[%d],"useSystemKnowledge":false}
                """.formatted(alphaId)));
        List<Integer> hitIds = JsonPath.read(scoped, "$.data.hits[*].documentId");
        assertThat(hitIds).isNotEmpty();
        assertThat(hitIds).allMatch(id -> id.longValue() == alphaId);
        assertThat(JsonPath.<String>read(scoped, "$.data.hits[0].content")).contains("固定知识片段甲");
        assertThat(JsonPath.<Map<String, Object>>read(scoped, "$.data.hits[0]"))
                .containsKeys("title", "documentId", "downloadPath").doesNotContainKey("metadata");
        assertThat(JsonPath.<String>read(scoped, "$.data.hits[0].downloadPath"))
                .isEqualTo("/knowledge-document/" + alphaId + "/download");
        assertThat(JsonPath.<Number>read(scoped, "$.data.hits[0].chunkIndex").intValue()).isZero();
        assertThat(JsonPath.<Number>read(scoped, "$.data.hits[0].score").doubleValue()).isCloseTo(1.0,
                Offset.offset(0.0001));
        assertThat(JsonPath.<String>read(scoped, "$.data.hits[0].docCategory")).isEqualTo("learning");

        String unscoped = ApiClient.requireOk(api.post(token, "/knowledge/retrievals", """
                {"query":"检索甲","useSystemKnowledge":false}
                """));
        List<String> categories = JsonPath.read(unscoped,
                "$.data.hits[?(@.documentId == " + alphaId + ")].docCategory");
        assertThat(categories).containsExactly("learning");

        String closed = ApiClient.requireOk(api.post(token, "/knowledge/retrievals", """
                {"query":"检索甲","ragDocumentIds":[],"useSystemKnowledge":false}
                """));
        assertThat(JsonPath.<Integer>read(closed, "$.data.hits.length()")).isZero();
        String repeated = ApiClient.requireOk(api.post(token, "/knowledge/retrievals", """
                {"query":"检索甲","ragDocumentIds":[%d,%d],"useSystemKnowledge":null}
                """.formatted(alphaId, alphaId)));
        assertThat(JsonPath.<List<Number>>read(repeated, "$.data.hits[*].documentId"))
                .isNotEmpty().allMatch(id -> id.longValue() == alphaId);
        String explicitNull = ApiClient.requireOk(api.post(token, "/knowledge/retrievals", """
                {"query":"检索甲","ragDocumentIds":null,"useSystemKnowledge":null}
                """));
        assertThat(JsonPath.<List<Number>>read(explicitNull, "$.data.hits[*].documentId"))
                .extracting(Number::longValue).contains(alphaId, betaId);
        assertThat(betaId).isNotEqualTo(alphaId);
    }

    @Test
    void 会话检索按枚举范围授权_系统开关控制通用资料且学习路径不进入会话() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long own = uploadId(token, "private.md", "本人私有知识");
        long system = uploadId(token, "system.md", "系统通用知识");
        long learning = uploadId(token, "learning.md", "学习路径知识");
        jdbcTemplate.update("UPDATE knowledge_documents SET scope=?,user_id=NULL WHERE id=?",
                KnowledgeScopeEnum.SYSTEM.getCode(), system);
        jdbcTemplate.update("UPDATE knowledge_documents SET scope=?,user_id=NULL WHERE id=?",
                KnowledgeScopeEnum.LEARNING_PATH.getCode(), learning);

        String privateOnly = ApiClient.requireOk(api.post(token, "/knowledge/retrievals",
                "{\"query\":\"知识\",\"useSystemKnowledge\":false}"));
        assertThat(JsonPath.<List<Number>>read(privateOnly, "$.data.hits[*].documentId"))
                .extracting(Number::longValue).containsExactly(own);
        String systemOnly = ApiClient.requireOk(api.post(token, "/knowledge/retrievals",
                "{\"query\":\"知识\",\"ragDocumentIds\":[],\"useSystemKnowledge\":true}"));
        assertThat(JsonPath.<List<Number>>read(systemOnly, "$.data.hits[*].documentId"))
                .extracting(Number::longValue).containsExactly(system);
        assertThat(JsonPath.<Map<String, Object>>read(systemOnly, "$.data.hits[0]"))
                .doesNotContainKey("metadata").doesNotContainKey("source");
        assertThat(JsonPath.<Map<String, Object>>read(systemOnly, "$.data.hits[0]").get("downloadPath")).isNull();
        String combined = ApiClient.requireOk(api.post(token, "/knowledge/retrievals",
                "{\"query\":\"知识\",\"useSystemKnowledge\":true}"));
        assertThat(JsonPath.<List<Number>>read(combined, "$.data.hits[*].documentId"))
                .extracting(Number::longValue).containsExactlyInAnyOrder(own, system).doesNotContain(learning);
        for (long id : List.of(system, learning)) {
            ApiClient.assertProblem(api.get(token, "/knowledge-document/" + id + "/download"), 404, 8012);
        }
        ApiClient.assertProblem(api.get(token, "/knowledge-document/" + system), 404, 8012);
        ApiClient.assertProblem(api.delete(token, "/knowledge-document/" + learning), 404, 8012);
    }

    @Test
    void 跨用户向量化与删除_拒绝访问且保留原文档和向量() throws Exception {
        TestUsers.Pair pair = testUsers.createPair();
        String token = testJwt.authorize(pair.userA());
        long documentId = uploadId(token, "private.md", "个人文档内容");
        var beforeDocument = jdbcTemplate.queryForMap("SELECT * FROM knowledge_documents WHERE id = ?", documentId);
        var beforeVectors = jdbcTemplate.queryForList(
                "SELECT * FROM knowledge_vectors WHERE document_id = ? ORDER BY id", documentId);
        assertThat(beforeVectors).isNotEmpty();
        CurrentActor otherActor = new CurrentActor(pair.userB().getId());

        assertThatThrownBy(() -> knowledgeEmbeddingService.embed(otherActor, documentId, beforeDocument.get("content").toString()))
                .isInstanceOf(BusinessException.class).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND.getCode());
        ApiClient.assertProblem(api.delete(testJwt.authorize(pair.userB()), "/knowledge-document/" + documentId), 404, 8012);

        assertThat(jdbcTemplate.queryForMap("SELECT * FROM knowledge_documents WHERE id = ?", documentId))
                .isEqualTo(beforeDocument);
        assertThat(jdbcTemplate.queryForList(
                "SELECT * FROM knowledge_vectors WHERE document_id = ? ORDER BY id", documentId))
                .isEqualTo(beforeVectors);
    }

    @MockitoSpyBean
    private KnowledgeFileStorageService files;

    @MockitoSpyBean
    private EmbeddingService embedding;

    @MockitoSpyBean
    private com.zdmj.modelService.service.ModelGateway modelGateway;

    @MockitoSpyBean
    private KnowledgeEmbeddingService documentEmbedding;

    @Autowired private Environment environment;
    @Autowired private KnowledgeDocumentService documents;

    @Test
    void 超过配置上限保留原文件且不保存部分向量() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        String text = "A".repeat(environment.getRequiredProperty("knowledge.document.max-extracted-chars", Integer.class) + 1);

        MvcResult result = uploadResult(token, "too-long.md", text);

        ApiClient.assertProblem(result, 400, ErrorCode.VALIDATION_ERROR.getCode());
        long id = JsonPath.<Number>read(result.getResponse().getContentAsString(), "$.documentId").longValue();
        assertThat(jdbcTemplate.queryForObject("SELECT file_status FROM knowledge_documents WHERE id=?", Integer.class, id))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT embedding_status FROM knowledge_documents WHERE id=?", Integer.class, id))
                .isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_vectors WHERE document_id=?", Integer.class, id))
                .isZero();
        assertThat(api.get(token, "/knowledge-document/" + id + "/download").getResponse().getContentAsByteArray())
                .isEqualTo(text.getBytes(StandardCharsets.UTF_8));
        Mockito.verifyNoInteractions(embedding);
    }

    @Test
    void 原文件保存下载和替换_返回原始字节且清理旧文件() throws Exception {
        var pair = testUsers.createPair();
        String token = testJwt.authorize(pair.userA());
        long id = uploadId(token, "项目说明.markdown", "原始文件内容");
        String key = jdbcTemplate.queryForObject("SELECT content FROM knowledge_documents WHERE id=?", String.class, id);
        assertThat(key).matches("user-" + pair.userA().getId() + "/[a-f0-9]{32}\\.md");
        assertThat(root().resolve(key)).exists();
        var result = api.get(token, "/knowledge-document/" + id + "/download");
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsByteArray()).isEqualTo("原始文件内容".getBytes(StandardCharsets.UTF_8));
        assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_DISPOSITION))
                .contains("attachment", "filename*", "%E9%A1%B9");
        assertThat(result.getResponse().getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("private, no-store");
        assertThat(result.getResponse().getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        String detail = ApiClient.requireOk(api.get(token, "/knowledge-document/" + id));
        assertThat(JsonPath.<String>read(detail, "$.data.content")).isEqualTo("/knowledge-document/" + id + "/download");
        assertThat(detail).doesNotContain(key);
        ApiClient.assertProblem(api.get(testJwt.authorize(pair.userB()), "/knowledge-document/" + id + "/download"), 404, 8012);
        var replace = multipart(ApiClient.PREFIX + "/knowledge-document").file(file("new.md", "替换后的原始文档内容"))
                .param("title", "新标题").param("id", Long.toString(id))
                .with(request -> { request.setMethod("PUT"); return request; });
        ApiClient.requireOk(api.exchange(replace, token, null));
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        assertThat(root().resolve(key)).doesNotExist();
        assertThat(api.get(token, "/knowledge-document/" + id + "/download").getResponse().getContentAsByteArray())
                .isEqualTo("替换后的原始文档内容".getBytes(StandardCharsets.UTF_8));
        String newKey = jdbcTemplate.queryForObject("SELECT content FROM knowledge_documents WHERE id=?", String.class, id);
        ApiClient.requireOk(api.delete(token, "/knowledge-document/" + id));
        assertThat(root().resolve(newKey)).doesNotExist();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_vectors WHERE document_id=?", Integer.class, id)).isZero();
    }

    @Test
    void 保存失败保留失败状态_嵌入失败仍可下载并显式重试() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        Mockito.doThrow(new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE))
                .when(files).save(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        var storageFailure = uploadResult(token, "failed.md", "保存失败");
        ApiClient.assertProblem(storageFailure, 503, 1013);
        String problem = storageFailure.getResponse().getContentAsString();
        assertThat(JsonPath.<String>read(problem, "$.instance")).startsWith(ApiClient.PREFIX + "/knowledge-document");
        assertThat(JsonPath.<String>read(problem, "$.traceId"))
                .isEqualTo(storageFailure.getResponse().getHeader("X-Trace-Id"));
        long failed = jdbcTemplate.queryForObject("SELECT id FROM knowledge_documents", Long.class);
        assertThat(JsonPath.<Number>read(problem, "$.documentId").longValue()).isEqualTo(failed);
        assertThat(jdbcTemplate.queryForObject("SELECT file_status FROM knowledge_documents WHERE id=?", Integer.class, failed)).isEqualTo(2);
        ApiClient.requireOk(api.delete(token, "/knowledge-document/" + failed));
        Mockito.reset(files);
        Mockito.doThrow(new IllegalStateException("embedding unavailable"))
                .when(embedding).embed(ArgumentMatchers.anyList());
        var embeddingFailure = uploadResult(token, "retry.md", "等待重新处理");
        ApiClient.assertProblem(embeddingFailure, 500, 1008);
        String embeddingProblem = embeddingFailure.getResponse().getContentAsString();
        assertThat(JsonPath.<String>read(embeddingProblem, "$.detail")).isEqualTo(ErrorCode.SYSTEM_EXCEPTION.getMessage());
        assertThat(embeddingProblem).doesNotContain("embedding unavailable");
        long id = jdbcTemplate.queryForObject("SELECT id FROM knowledge_documents", Long.class);
        assertThat(jdbcTemplate.queryForObject("SELECT embedding_status FROM knowledge_documents WHERE id=?", Integer.class, id)).isEqualTo(4);
        assertThat(api.get(token, "/knowledge-document/" + id + "/download").getResponse().getStatus()).isEqualTo(200);
        Mockito.reset(embedding);
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        assertThat(jdbcTemplate.queryForObject("SELECT embedding_status FROM knowledge_documents WHERE id=?", Integer.class, id)).isEqualTo(3);
    }

    @Test
    void 删除失败保留删除中状态_重试删除清理原文件和向量() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "a.md", "原始文件的内容甲");
        Mockito.doThrow(new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE))
                .when(files).delete(ArgumentMatchers.any(), ArgumentMatchers.anyString());
        ApiClient.assertProblem(api.delete(token, "/knowledge-document/" + id), 503, 1013);
        assertThat(jdbcTemplate.queryForObject("SELECT file_status FROM knowledge_documents WHERE id=?", Integer.class, id)).isEqualTo(3);
        ApiClient.assertProblem(api.get(token, "/knowledge-document/" + id + "/download"), 409, 8016);
        Mockito.reset(files);
        ApiClient.requireOk(api.delete(token, "/knowledge-document/" + id));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_documents", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_vectors", Integer.class)).isZero();
        try (var paths = Files.walk(root())) {
            assertThat(paths.filter(Files::isRegularFile).toList()).isEmpty();
        }
    }

    @Test
    void 统一更新接口_缺少编号或非法标题及空文件拒绝_原文档保持不变() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "before.md", "更新前的原始内容");
        var snapshot = jdbcTemplate.queryForMap("SELECT * FROM knowledge_documents WHERE id=?", id);
        var missingId = multipart(ApiClient.PREFIX + "/knowledge-document").param("title", "标题")
                .with(request -> { request.setMethod("PUT"); return request; });
        ApiClient.assertProblem(api.exchange(missingId, token, null), 400, 1001);
        for (String title : List.of(" ", "长".repeat(501))) {
            var invalidTitle = multipart(ApiClient.PREFIX + "/knowledge-document")
                    .param("id", Long.toString(id)).param("title", title)
                    .with(request -> { request.setMethod("PUT"); return request; });
            ApiClient.assertProblem(api.exchange(invalidTitle, token, null), 400, 1001);
        }
        var invalidSource = multipart(ApiClient.PREFIX + "/knowledge-document")
                .param("id", Long.toString(id)).param("title", "新标题").param("content", "other.md")
                .with(request -> { request.setMethod("PUT"); return request; });
        ApiClient.assertProblem(api.exchange(invalidSource, token, null), 400, 1001);
        var emptyFile = multipart(ApiClient.PREFIX + "/knowledge-document").file(file("empty.md", ""))
                .param("id", Long.toString(id)).param("title", "新标题")
                .with(request -> { request.setMethod("PUT"); return request; });
        ApiClient.assertProblem(api.exchange(emptyFile, token, null), 400, 1009);
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM knowledge_documents WHERE id=?", id)).isEqualTo(snapshot);
    }

    @Test
    void 非法上传与JSON创建拒绝_不创建文档() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        ApiClient.assertProblem(uploadResult(token, "a.exe", "非法类型"), 400, 8009);
        var jsonCreation = api.post(token, "/knowledge-document", """
                {"title":"外部来源","content":"https://evil.example/a.pdf"}
                """);
        assertThat(jsonCreation.getResponse().getStatus()).isEqualTo(415);
        assertThat(jsonCreation.getResponse().getContentType()).isEqualTo("application/problem+json");
        String problem = jsonCreation.getResponse().getContentAsString();
        assertThat(JsonPath.<Integer>read(problem, "$.status")).isEqualTo(415);
        assertThat(JsonPath.<java.util.Map<String, Object>>read(problem, "$")).doesNotContainKey("code");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_documents", Integer.class)).isZero();
    }

    @Test
    void 替换事务失败保留原件和向量_恢复时兼容旧的待处理属性() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "before.md", "原文件正文");
        String fields = "SELECT content, title, content_hash, chunk_count, last_embedded_at FROM knowledge_documents WHERE id=?";
        String chunks = "SELECT * FROM knowledge_vectors WHERE document_id=? ORDER BY id";
        var original = jdbcTemplate.queryForMap(fields, id);
        var vectors = jdbcTemplate.queryForList(chunks, id);
        jdbcTemplate.execute("""
                CREATE FUNCTION reject_vector_removal() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'injected failure'; END $$
                """);
        try {
            jdbcTemplate.execute("""
                    CREATE TRIGGER reject_vector_removal BEFORE DELETE ON knowledge_vectors
                    FOR EACH ROW EXECUTE FUNCTION reject_vector_removal()
                    """);
            ApiClient.assertProblem(replaceResult(token, id, "after.md", "替换正文"), 500, 1008);
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS reject_vector_removal ON knowledge_vectors");
            jdbcTemplate.execute("DROP FUNCTION reject_vector_removal()");
        }
        assertThat(jdbcTemplate.queryForMap(fields, id)).isEqualTo(original);
        assertThat(jdbcTemplate.queryForList(chunks, id)).isEqualTo(vectors);
        String pending = jdbcTemplate.queryForObject(
                "SELECT metadata->>'pendingKey' FROM knowledge_documents WHERE id=? AND file_status=1", String.class, id);
        assertThat(root().resolve(pending)).exists();
        jdbcTemplate.update("""
                UPDATE knowledge_documents SET metadata = metadata || '{"pendingFile":{},"pendingTitle":"旧标题"}'::jsonb
                WHERE id=?
                """, id);
        String detail = ApiClient.requireOk(api.get(token, "/knowledge-document/" + id));
        assertThat(JsonPath.<Boolean>read(detail, "$.data.metadata.canRestoreOriginal")).isTrue();
        assertThat(detail).doesNotContain("pendingFile", "pendingKey", "pendingTitle", pending);
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        assertThat(root().resolve(pending)).doesNotExist();
        assertThat(jdbcTemplate.queryForObject("SELECT metadata::text FROM knowledge_documents WHERE id=?", String.class, id))
                .doesNotContain("pendingFile", "pendingKey", "pendingTitle");
        assertThat(fileKey(id)).isEqualTo(original.get("content"));
    }

    @Test
    void 清理旧文件失败_保留新文件及清理标识直到重试成功() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "before.md", "原始正文");
        String old = fileKey(id);
        Mockito.doThrow(new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE)).doCallRealMethod()
                .when(files).delete(ArgumentMatchers.any(), ArgumentMatchers.eq(old));
        ApiClient.assertProblem(replaceResult(token, id, "after.md", "新的正文"), 503, 1013);
        assertThat(jdbcTemplate.queryForMap("""
                SELECT file_status, embedding_status, metadata->>'retiredFile' AS retired
                FROM knowledge_documents WHERE id=?
                """, id)).containsEntry("file_status", 1).containsEntry("embedding_status", 3).containsEntry("retired", old);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_vectors WHERE document_id=?", Integer.class, id))
                .isGreaterThan(0);
        Mockito.clearInvocations(embedding);
        assertThat(root().resolve(old)).exists();
        assertThat(api.get(token, "/knowledge-document/" + id + "/download").getResponse().getContentAsByteArray())
                .isEqualTo("新的正文".getBytes(StandardCharsets.UTF_8));
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        assertThat(root().resolve(old)).doesNotExist();
        Mockito.verifyNoInteractions(embedding);
        assertThat(jdbcTemplate.queryForMap("""
                SELECT embedding_status, metadata->>'retiredFile' AS retired FROM knowledge_documents WHERE id=?
                """, id)).containsEntry("embedding_status", 3).containsEntry("retired", null);
    }

    @Test
    void 两个同步请求分开执行_相同摘要替换保留全部原向量及完成时间() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        var save = multipart(ApiClient.PREFIX + "/knowledge-document").file(file("first.md", "相同正文"))
                .param("title", "原标题");
        Mockito.clearInvocations(embedding);
        MvcResult uploaded = api.exchange(save, token, null);
        long id = ApiClient.dataId(uploaded);
        assertThat(JsonPath.<String>read(uploaded.getResponse().getContentAsString(), "$.data.embeddingStatus")).isEqualTo("PENDING");
        Mockito.verifyNoInteractions(embedding);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_vectors WHERE document_id=?", Integer.class, id)).isZero();
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        var rows = jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=? ORDER BY id", id);
        var completed = jdbcTemplate.queryForObject("SELECT last_embedded_at FROM knowledge_documents WHERE id=?", java.sql.Timestamp.class, id);
        String old = fileKey(id);
        Mockito.clearInvocations(embedding);
        var replace = multipart(ApiClient.PREFIX + "/knowledge-document").file(file("renamed.md", "相同正文"))
                .param("title", "新标题").param("id", Long.toString(id))
                .with(request -> { request.setMethod("PUT"); return request; });
        ApiClient.requireOk(api.exchange(replace, token, null));
        assertThat(fileKey(id)).isEqualTo(old);
        Mockito.verifyNoInteractions(embedding);
        ((KnowledgeDocumentServiceImpl) org.springframework.test.util.AopTestUtils.getTargetObject(documents)).recover();
        String processed = ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        assertThat(JsonPath.<String>read(processed, "$.data.title")).isEqualTo("新标题");
        assertThat(JsonPath.<String>read(processed, "$.data.metadata.fileName")).isEqualTo("renamed.md");
        Mockito.verifyNoInteractions(embedding);
        assertThat(jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=? ORDER BY id", id)).isEqualTo(rows);
        assertThat(jdbcTemplate.queryForObject("SELECT last_embedded_at FROM knowledge_documents WHERE id=?", java.sql.Timestamp.class, id)).isEqualTo(completed);
        assertThat(root().resolve(old)).doesNotExist();
    }

    @Test
    void 替换摘要相同但原向量失效时重新生成() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "old.md", "相同正文");
        jdbcTemplate.update("UPDATE knowledge_documents SET embedding_status=4 WHERE id=?", id);
        Mockito.clearInvocations(embedding);
        String view = ApiClient.requireOk(replaceResult(token, id, "new.md", "相同正文"));
        Mockito.verify(embedding).embed(ArgumentMatchers.anyList());
        assertThat(JsonPath.<Boolean>read(view, "$.data.searchable")).isTrue();
        assertThat(jdbcTemplate.queryForList("SELECT metadata FROM knowledge_vectors WHERE document_id=?", id))
                .isNotEmpty().allSatisfy(row -> assertThat(row.get("metadata")).isNull());
    }

    @Test
    void 替换处理被中断时恢复原件且保留原向量() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "old.md", "旧正文");
        String old = fileKey(id);
        var replace = multipart(ApiClient.PREFIX + "/knowledge-document").file(file("new.md", "新正文"))
                .param("title", "新标题").param("id", Long.toString(id))
                .with(request -> { request.setMethod("PUT"); return request; });
        String saved = ApiClient.requireOk(api.exchange(replace, token, null));
        assertThat(JsonPath.<Boolean>read(saved, "$.data.metadata.processingPending")).isTrue();
        jdbcTemplate.update("UPDATE knowledge_documents SET metadata=metadata || jsonb_build_object('pendingRunning', true) WHERE id=?", id);
        ((KnowledgeDocumentServiceImpl) documents).recover();
        String view = ApiClient.requireOk(api.get(token, "/knowledge-document/" + id));
        assertThat(JsonPath.<Boolean>read(view, "$.data.metadata.canRestoreOriginal")).isTrue();
        Mockito.clearInvocations(embedding);
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        Mockito.verifyNoInteractions(embedding);
        assertThat(fileKey(id)).isEqualTo(old);
    }

    @Test
    void 替换模型失败保持原版本_恢复不重复生成原向量() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "old.md", "原始正文");
        String fields = "SELECT content,title,content_hash,chunk_count,last_embedded_at,embedding_status,file_status FROM knowledge_documents WHERE id=?";
        var before = jdbcTemplate.queryForMap(fields, id);
        var vectors = jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=?", id);
        Mockito.doThrow(new IllegalStateException("模型不可用"))
                .when(embedding).embed(ArgumentMatchers.anyList());
        ApiClient.assertProblem(replaceResult(token, id, "new.md", "新正文"), 500, 1008);
        assertThat(jdbcTemplate.queryForMap(fields, id)).isEqualTo(before);
        assertThat(jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=?", id)).isEqualTo(vectors);
        String view = ApiClient.requireOk(api.get(token, "/knowledge-document/" + id));
        assertThat(JsonPath.<Boolean>read(view, "$.data.searchable")).isTrue();
        assertThat(JsonPath.<Boolean>read(view, "$.data.metadata.canRestoreOriginal")).isTrue();
        Mockito.clearInvocations(embedding);
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        Mockito.verifyNoInteractions(embedding);
        assertThat(jdbcTemplate.queryForMap(fields, id)).isEqualTo(before);
        assertThat(jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=?", id)).isEqualTo(vectors);
    }

    @Test
    void 替换写入期间拒绝第二次替换且只登记待写入标识() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "before.md", "替换前的内容");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Mockito.doAnswer(call -> {
            started.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(files).save(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> replaceResult(token, id, "first.md", "第一次替换"));
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                ApiClient.assertProblem(replaceResult(token, id, "second.md", "第二次替换"), 409, 8016);
                assertThat(jdbcTemplate.queryForObject("SELECT metadata::text FROM knowledge_documents WHERE id=?",
                        String.class, id)).contains("pendingKey").doesNotContain("pendingFile", "pendingTitle");
            } finally {
                release.countDown();
            }
            ApiClient.requireOk(first.get(10, TimeUnit.SECONDS));
        }
        assertThat(api.get(token, "/knowledge-document/" + id + "/download").getResponse().getContentAsByteArray())
                .isEqualTo("第一次替换".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void 替换准备期间原资料仍可检索下载_新向量成功后一起发布() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = uploadId(token, "before.md", "替换前的正文");
        String key = fileKey(id);
        var original = jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=?", id);
        Mockito.doAnswer(call -> {
            assertThat(fileKey(id)).isEqualTo(key);
            assertThat(jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=?", id)).isEqualTo(original);
            String view = ApiClient.requireOk(api.get(token, "/knowledge-document/" + id));
            assertThat(JsonPath.<Boolean>read(view, "$.data.searchable")).isTrue();
            assertThat(api.get(token, "/knowledge-document/" + id + "/download").getResponse().getContentAsByteArray())
                    .isEqualTo("替换前的正文".getBytes(StandardCharsets.UTF_8));
            ApiClient.assertProblem(api.post(token, "/knowledge-document/" + id + "/embedding", null), 409, 8016);
            ApiClient.assertProblem(replaceResult(token, id, "concurrent.md", "并发替换"), 409, 8016);
            ApiClient.assertProblem(api.delete(token, "/knowledge-document/" + id), 409, 8016);
            return call.callRealMethod();
        }).when(embedding).embed(ArgumentMatchers.anyList());
        Mockito.doAnswer(call -> {
            editTitle(token, id, "清理期间");
            return call.callRealMethod();
        }).when(files).delete(ArgumentMatchers.any(), ArgumentMatchers.eq(key));
        String result = ApiClient.requireOk(replaceResult(token, id, "after.md", "新文档内容"));
        assertThat(JsonPath.<String>read(result, "$.data.title")).isEqualTo("清理期间");
        assertThat(JsonPath.<Boolean>read(result, "$.data.searchable")).isTrue();
        assertThat(fileKey(id)).isNotEqualTo(key);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 3})
    void 原文件不可用时拒绝向量化_保留文档和向量且不调用模型(int fileStatus) throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = uploadId(token, "original.md", "已经生成向量的资料");
        jdbcTemplate.update("UPDATE knowledge_documents SET file_status=? WHERE id=?", fileStatus, id);
        var document = jdbcTemplate.queryForMap("SELECT * FROM knowledge_documents WHERE id=?", id);
        var vectors = jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=? ORDER BY id", id);
        Mockito.clearInvocations(embedding);

        ApiClient.assertProblem(api.post(token, "/knowledge-document/" + id + "/embedding", null), 409, 8016);

        Mockito.verifyNoInteractions(embedding);
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM knowledge_documents WHERE id=?", id)).isEqualTo(document);
        assertThat(jdbcTemplate.queryForList("SELECT * FROM knowledge_vectors WHERE document_id=? ORDER BY id", id))
                .isEqualTo(vectors);
    }

    @Test
    void 向量化期间删除文档_结束后不能重新插入向量() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = uploadId(token, "a.md", "并发测试内容");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            started.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(embedding).embed(ArgumentMatchers.anyList());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var future = executor.submit(() -> knowledgeEmbeddingService.embed(new CurrentActor(user.getId()), id, fileKey(id)));
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                ApiClient.assertProblem(api.post(token, "/knowledge-document/" + id + "/embedding", null), 409, 8016);
                var replacement = multipart(ApiClient.PREFIX + "/knowledge-document")
                        .file(file("replacement.md", "同时替换的原始文档内容"))
                        .param("title", "替换标题").param("id", Long.toString(id))
                        .with(request -> { request.setMethod("PUT"); return request; });
                ApiClient.assertProblem(api.exchange(replacement, token, null), 409, 8016);
                ApiClient.requireOk(api.delete(token, "/knowledge-document/" + id));
            } finally { release.countDown(); }
            assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_vectors WHERE document_id=?", Integer.class, id)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "retry"})
    void 文件确认后被再次替换_原请求拒绝处理后续文件(String operation) throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long existing = uploadId(token, "before.md", "已经保存的原文件内容");
        Mockito.clearInvocations(embedding);
        var paused = new AtomicBoolean();
        var documentId = new AtomicLong();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            if (paused.compareAndSet(false, true)) {
                documentId.set(invocation.getArgument(1));
                started.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(documentEmbedding).embed(ArgumentMatchers.any(), ArgumentMatchers.anyLong(), ArgumentMatchers.anyString());

        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> switch (operation) {
                case "create" -> uploadResult(token, "first.md", "本次新建文档的正文");
                case "replace" -> replaceResult(token, existing, "first.md", "本次替换文档的正文");
                case "retry" -> api.post(token, "/knowledge-document/" + existing + "/embedding", null);
                default -> throw new IllegalArgumentException("未知测试操作");
            });
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                long id = documentId.get();
                ApiClient.requireOk(replaceResult(token, id, "second.md", "后续替换文档的正文"));
                var saved = jdbcTemplate.queryForMap("SELECT * FROM knowledge_documents WHERE id=?", id);
                var chunks = jdbcTemplate.queryForList(
                        "SELECT * FROM knowledge_vectors WHERE document_id=? ORDER BY id", id);
                release.countDown();

                ApiClient.assertProblem(pending.get(10, TimeUnit.SECONDS), 409, 8016);

                assertThat(jdbcTemplate.queryForMap("SELECT * FROM knowledge_documents WHERE id=?", id)).isEqualTo(saved);
                assertThat(jdbcTemplate.queryForList(
                        "SELECT * FROM knowledge_vectors WHERE document_id=? ORDER BY id", id)).isEqualTo(chunks);
                Mockito.verify(embedding).embed(ArgumentMatchers.anyList());
            } finally {
                release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 两个重试交错清理文件_只处理同一快照且保留最终状态(boolean restore) throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = uploadId(token, "original.md", "保留的当前原文件内容");
        String currentKey = fileKey(id);
        String cleanupKey = "user-" + user.getId() + "/" + "c".repeat(32) + ".md";
        Files.writeString(root().resolve(cleanupKey), "需要清理的文件内容");
        jdbcTemplate.update("UPDATE knowledge_documents SET file_status=?, metadata=metadata || jsonb_build_object(?::text,?::text) WHERE id=?",
                restore ? 2 : 1, restore ? "pendingKey" : "retiredFile", cleanupKey, id);
        jdbcTemplate.update("UPDATE knowledge_documents SET embedding_status=4 WHERE id=?", id);
        var cleaning = new CountDownLatch(2);
        var modelStarted = new CountDownLatch(1);
        var modelRelease = new CountDownLatch(1);
        var requestFinished = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            cleaning.countDown();
            assertThat(cleaning.await(10, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(files).delete(ArgumentMatchers.any(), ArgumentMatchers.eq(cleanupKey));
        Mockito.clearInvocations(embedding);
        Mockito.doAnswer(invocation -> {
            modelStarted.countDown();
            assertThat(modelRelease.await(10, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(embedding).embed(ArgumentMatchers.anyList());

        try (var executor = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<MvcResult> retry = () -> {
                try {
                    return api.post(token, "/knowledge-document/" + id + "/embedding", null);
                } finally {
                    requestFinished.countDown();
                }
            };
            var first = executor.submit(retry);
            var second = executor.submit(retry);
            try {
                assertThat(modelStarted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(requestFinished.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                modelRelease.countDown();
            }
            var results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(results).extracting(result -> result.getResponse().getStatus()).containsExactlyInAnyOrder(200, 409);
            for (MvcResult result : results) {
                if (result.getResponse().getStatus() == 409) {
                    ApiClient.assertProblem(result, 409, 8016);
                }
            }
        }
        assertThat(fileKey(id)).isEqualTo(currentKey);
        assertThat(root().resolve(currentKey)).exists();
        assertThat(root().resolve(cleanupKey)).doesNotExist();
        assertThat(jdbcTemplate.queryForMap("SELECT file_status,embedding_status,jsonb_exists(metadata,'pendingKey') AS pending,jsonb_exists(metadata,'retiredFile') AS retired FROM knowledge_documents WHERE id=?", id))
                .containsEntry("file_status", 1).containsEntry("embedding_status", 3)
                .containsEntry("pending", false).containsEntry("retired", false);
        Mockito.verify(embedding).embed(ArgumentMatchers.anyList());
    }

    @Test
    void 替换失败恢复原文档_进程中断状态可重新处理和删除() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = uploadId(token, "before.md", "替换前的原始文档内容");
        String originalKey = jdbcTemplate.queryForObject("SELECT content FROM knowledge_documents WHERE id=?", String.class, id);
        Mockito.doThrow(new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE))
                .when(files).save(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        var replace = multipart(ApiClient.PREFIX + "/knowledge-document").file(file("after.md", "替换后的原始文档内容"))
                .param("title", "替换标题").param("id", Long.toString(id))
                .with(request -> { request.setMethod("PUT"); return request; });
        var failed = api.exchange(replace, token, null);
        ApiClient.assertProblem(failed, 503, 1013);
        assertThat(JsonPath.<Number>read(failed.getResponse().getContentAsString(), "$.documentId").longValue()).isEqualTo(id);
        assertThat(root().resolve(originalKey)).exists();
        Mockito.reset(files);
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        assertThat(api.get(token, "/knowledge-document/" + id + "/download").getResponse().getContentAsByteArray())
                .isEqualTo("替换前的原始文档内容".getBytes(StandardCharsets.UTF_8));
        assertThat(jdbcTemplate.queryForObject("SELECT jsonb_exists(metadata, 'pendingKey') FROM knowledge_documents WHERE id=?", Boolean.class, id)).isFalse();
        jdbcTemplate.update("UPDATE knowledge_documents SET embedding_status=2 WHERE id=?", id);
        long writing = uploadId(token, "writing.md", "进程中断的原文件内容");
        jdbcTemplate.update("UPDATE knowledge_documents SET file_status=0 WHERE id=?", writing);
        ((KnowledgeDocumentServiceImpl) documents).recover();
        assertThat(jdbcTemplate.queryForObject("SELECT embedding_status FROM knowledge_documents WHERE id=?", Integer.class, id)).isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject("SELECT file_status FROM knowledge_documents WHERE id=?", Integer.class, writing)).isEqualTo(2);
        ApiClient.requireOk(api.post(token, "/knowledge-document/" + id + "/embedding", null));
        ApiClient.requireOk(api.delete(token, "/knowledge-document/" + writing));
    }

    @Test
    void 首次并发上传_分别保存两篇本人私有文档() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> { start.await(10, TimeUnit.SECONDS); return uploadId(token, "first.md", "并发上传的第一份文档"); });
            var second = executor.submit(() -> { start.await(10, TimeUnit.SECONDS); return uploadId(token, "second.md", "并发上传的第二份文档"); });
            assertThat(first.get(15, TimeUnit.SECONDS)).isNotEqualTo(second.get(15, TimeUnit.SECONDS));
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM knowledge_documents WHERE user_id=? AND file_status=1 AND embedding_status=3", Integer.class, user.getId())).isEqualTo(2);
    }

    @Test
    void 原文件确认事务失败_保留失败记录和原文件供清理() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        Mockito.doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            jdbcTemplate.execute("CREATE FUNCTION reject_knowledge_ready() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.file_status=1 THEN RAISE EXCEPTION 'injected failure'; END IF; RETURN NEW; END $$");
            jdbcTemplate.execute("CREATE TRIGGER reject_knowledge_ready BEFORE UPDATE ON knowledge_documents FOR EACH ROW EXECUTE FUNCTION reject_knowledge_ready()");
            return result;
        }).when(files).save(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        try {
            var failure = uploadResult(token, "transaction.md", "数据库确认失败的原始文档");
            ApiClient.assertProblem(failure, 500, 1008);
            long id = JsonPath.<Number>read(failure.getResponse().getContentAsString(), "$.documentId").longValue();
            assertThat(jdbcTemplate.queryForObject("SELECT file_status FROM knowledge_documents WHERE id=?", Integer.class, id)).isEqualTo(2);
            String key = jdbcTemplate.queryForObject("SELECT content FROM knowledge_documents WHERE id=?", String.class, id);
            assertThat(root().resolve(key)).exists();
            ApiClient.requireOk(api.delete(token, "/knowledge-document/" + id));
            assertThat(root().resolve(key)).doesNotExist();
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS reject_knowledge_ready ON knowledge_documents");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS reject_knowledge_ready()");
        }
    }

    @Test
    void 原文件备份与摘要检查_缺失或损坏阻止发布() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = uploadId(token, "legacy.md", "需要备份的原始文档内容");
        String key = jdbcTemplate.queryForObject("SELECT content FROM knowledge_documents WHERE id=?", String.class, id);
        assertThat(key).matches("user-" + user.getId() + "/[a-f0-9]{32}\\.md");
        byte[] source = Files.readAllBytes(root().resolve(key));
        assertThat(api.get(token, "/knowledge-document/" + id + "/download").getResponse().getContentAsByteArray()).isEqualTo(source);
        var backups = Files.createTempDirectory("zdmj-storage-backup-").toRealPath();
        assertThat(maintenance("check", backups)).contains("原文件检查通过");
        assertThat(maintenance("backup", backups)).contains("备份完成");
        try (var paths = Files.walk(backups)) {
            assertThat(paths.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).toList())
                    .containsExactlyInAnyOrder("database.dump", "knowledge.tar");
        }
        Path snapshot;
        try (var paths = Files.list(backups)) { snapshot = paths.findFirst().orElseThrow(); }
        var postgres = TestContainers.POSTGRES;
        var createDb = postgres.execInContainer("createdb", "-U", "test", "storage_restore");
        assertThat(createDb.getExitCode()).isZero();
        var restoreOutput = Files.createTempFile("zdmj-restore-", ".log");
        var restore = new ProcessBuilder("docker", "exec", "-i", postgres.getContainerId(), "pg_restore", "--exit-on-error", "--no-owner", "-U", "test", "-d", "storage_restore")
                .redirectInput(snapshot.resolve("database.dump").toFile()).redirectErrorStream(true).redirectOutput(restoreOutput.toFile()).start();
        assertThat(restore.waitFor(20, TimeUnit.SECONDS)).isTrue();
        assertThat(restore.exitValue()).as(Files.readString(restoreOutput)).isZero();
        assertThat(postgres.execInContainer("psql", "-At", "-U", "test", "-d", "storage_restore", "-c", "SELECT content FROM knowledge_documents WHERE id=" + id).getStdout().trim()).isEqualTo(key);
        var restoredFiles = Files.createTempDirectory("zdmj-files-restored-");
        var extract = new ProcessBuilder("tar", "-xf", snapshot.resolve("knowledge.tar").toString(), "-C", restoredFiles.toString()).start();
        assertThat(extract.waitFor(10, TimeUnit.SECONDS)).isTrue();
        assertThat(extract.exitValue()).isZero();
        assertThat(Files.readAllBytes(restoredFiles.resolve("knowledge").resolve(key))).isEqualTo(source);
        Files.writeString(root().resolve(key), "损坏");
        assertThat(maintenance("check", backups)).contains("摘要不符");
    }

    /** 维护命令使用真实隔离 PostgreSQL；Compose 查询和宿主机 UID 由测试替身提供。 */
    /**
     * 读取本次测试预期处理的原文件标识。
     * @param id 文档编号
     * @return 当前原文件的服务器标识
     */
    /**
     * 通过统一入口更新文档标题。
     * @param token 当前用户令牌
     * @param id 文档编号
     * @param title 新标题
     */
    private void editTitle(String token, long id, String title) throws Exception {
        var edit = multipart(ApiClient.PREFIX + "/knowledge-document").param("id", Long.toString(id))
                .param("title", title).param("content", "/knowledge-document/" + id + "/download")
                .with(request -> { request.setMethod("PUT"); return request; });
        ApiClient.requireOk(api.exchange(edit, token, null));
    }

    private String fileKey(long id) {
        return jdbcTemplate.queryForObject("SELECT content FROM knowledge_documents WHERE id=?", String.class, id);
    }

    /**
     * 通过统一更新入口替换原文件。
     * @param token 当前用户令牌
     * @param id 文档编号
     * @param name 原文件名称
     * @param text 原文件正文
     * @return HTTP 请求执行结果
     */
    private MvcResult replaceResult(String token, long id, String name, String text) throws Exception {
        var request = multipart(ApiClient.PREFIX + "/knowledge-document").file(file(name, text))
                .param("title", "替换后的标题").param("id", Long.toString(id))
                .with(servletRequest -> { servletRequest.setMethod("PUT"); return servletRequest; });
        MvcResult staged = api.exchange(request, token, null);
        if (staged.getResponse().getStatus() != 200) return staged;
        return api.post(token, "/knowledge-document/" + id + "/embedding", null);
    }

    private String maintenance(String action, Path backups) throws Exception {
        var repository = Path.of(System.getProperty("zdmj.repo.root"));
        String shell = Files.readString(repository.resolve("deploy/deploy_backend.sh"));
        String script = shell.split("<<'PYTHON'\\n", 2)[1].split("\\nPYTHON", 2)[0];
        String bootstrap = """
                import os, pathlib, subprocess, json
                actual_run = subprocess.run
                def isolated_run(command, **options):
                    if 'config' in command:
                        return subprocess.CompletedProcess(command, 0, json.dumps({'services': {'backend': {'volumes': [{'source': os.environ['STORAGE_TEST_ROOT'], 'target': '/app/data/knowledge'}]}}}))
                    if 'ps' in command:
                        return subprocess.CompletedProcess(command, 0, '')
                    if 'psql' in command[-1]:
                        command = ['docker','exec','-i',os.environ['STORAGE_TEST_POSTGRES'],'psql','-X','-v','ON_ERROR_STOP=1','-At','-U','test','-d','test']
                    elif 'pg_dump' in command[-1]:
                        command = ['docker','exec','-i',os.environ['STORAGE_TEST_POSTGRES'],'pg_dump','-Fc','-U','test','-d','test']
                    return actual_run(command, **options)
                subprocess.run = isolated_run
                original_stat = pathlib.Path.stat
                def isolated_stat(path, **options):
                    result = original_stat(path, **options)
                    if str(path) == os.environ['STORAGE_TEST_ROOT']:
                        items = list(result); items[4] = 10001; items[5] = 10001; items[0] = (items[0] & ~0o777) | 0o750
                        return os.stat_result(items)
                    return result
                pathlib.Path.stat = isolated_stat
                os.chown = lambda *arguments: None
                """;
        var builder = new ProcessBuilder("python3", "-c", bootstrap + script, repository.toString(), "test.env", action);
        builder.environment().put("STORAGE_TEST_ROOT", root().toString());
        builder.environment().put("STORAGE_TEST_POSTGRES", TestContainers.POSTGRES.getContainerId());
        builder.environment().put("KNOWLEDGE_BACKUP_ROOT", backups.toString());
        var output = Files.createTempFile("zdmj-maintenance-", ".log");
        var process = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start();
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        return Files.readString(output);
    }

    private Path root() { return Path.of(environment.getRequiredProperty("knowledge.storage.root")); }
    private MockMultipartFile file(String name, String text) {
        return new MockMultipartFile("file", name, "text/markdown", text.getBytes(StandardCharsets.UTF_8));
    }
    private MvcResult uploadResult(String token, String name, String text) throws Exception {
        MvcResult saved = mockMvc.perform(multipart(ApiClient.PREFIX + "/knowledge-document").file(file(name, text))
                .param("title", "知识文档")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andReturn();
        if (saved.getResponse().getStatus() != 200) return saved;
        return api.post(token, "/knowledge-document/" + ApiClient.dataId(saved) + "/embedding", null);
    }
    private long uploadId(String token, String name, String text) throws Exception {
        return ApiClient.dataId(uploadResult(token, name, text));
    }
}
