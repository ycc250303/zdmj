package com.zdmj.integration.ai;

import com.jayway.jsonpath.JsonPath;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.modelService.api.ModelGateway;
import com.zdmj.modelService.api.ModelRequest;
import com.zdmj.modelService.api.PromptSpec;
import com.zdmj.modelService.api.UserLlmConfigChecker;
import com.zdmj.modelService.enums.ModelCode;
import com.zdmj.modelService.service.impl.ModelGatewayImpl;
import com.zdmj.modelService.support.ModelClientFactory;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import reactor.core.publisher.Flux;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 模型配置接口使用真实持久化、解密和按次读取配置，供应商客户端由确定性替身提供。 */
@AutoConfigureMockMvc
class UserLlmConfigFlowIT extends IntegrationTestBase {

    @MockitoBean
    private ModelClientFactory clients;

    /** 替换公共测试配置中的网关替身，使模型调用使用生产网关读取当前配置。 */
    @MockitoBean(name = "testModelGateway")
    private ModelGateway testModelGateway;

    @MockitoBean(name = "testUserLlmConfigChecker")
    private UserLlmConfigChecker configChecker;

    @Autowired
    @Qualifier("userLlmConfigServiceImpl")
    private UserLlmConfigChecker realConfigChecker;

    @Autowired
    @Qualifier("modelGatewayImpl")
    private ModelGatewayImpl gateway;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final ApiClient api;
    private final MockMvc mockMvc;
    private final TestUsers testUsers;
    private final TestJwt testJwt;
    private final JdbcTemplate jdbcTemplate;

    private CurrentActor actor;
    private String token;
    private String tokenB;
    private Long otherUserId;
    private ChatModel probe;

    @Autowired
    UserLlmConfigFlowIT(DatabaseCleaner cleaner, MockMvc mockMvc, TestUsers testUsers,
            TestJwt testJwt, JdbcTemplate jdbcTemplate) {
        super(cleaner);
        this.api = new ApiClient(mockMvc);
        this.mockMvc = mockMvc;
        this.testUsers = testUsers;
        this.testJwt = testJwt;
        this.jdbcTemplate = jdbcTemplate;
    }

    @BeforeEach
    void authorizeUser() {
        var pair = testUsers.createPair();
        var user = pair.userA();
        otherUserId = pair.userB().getId();
        tokenB = testJwt.authorize(pair.userB());
        actor = new CurrentActor(user.getId());
        token = testJwt.authorize(user);
        probe = mock(ChatModel.class);
        when(probe.getOptions()).thenReturn(ChatOptions.builder().build());
        when(clients.buildProbe(any(), any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return probe;
        });
        when(probe.call(any(Prompt.class))).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new ChatResponse(List.of(new Generation(new AssistantMessage("pong"))));
        });
        // 1.业务接口只替换外部模型结果，配置预检查委托生产配置管理实现读取真实数据库。
        doAnswer(invocation -> {
            realConfigChecker.requireConfig(invocation.getArgument(0));
            return null;
        }).when(configChecker).requireConfig(any());
    }

    @Test
    void 未配置模型_默认权重命中关键词_返回权重且不调用模型() throws Exception {
        long jobId = ApiClient.dataId(api.post(token, "/jobs", """
                {"jobName":"Java 后端开发", "companyName":"权重测试公司",
                 "description":"使用 Java、Spring Boot、MyBatis、MySQL 和 Redis 开发业务接口",
                 "location":"上海", "salaryMin":10000, "salaryMax":20000, "salaryType":2}
                """));

        String response = ApiClient.requireOk(api.get(token, "/matches/jobs/" + jobId + "/weights"));

        assertThat(JsonPath.<Number>read(response, "$.data.professionalSkill").doubleValue()).isEqualTo(0.45);
        verify(testModelGateway, never()).generateStructured(any(), any(), any());
        verify(clients, never()).buildUserModel(any(), any());
    }

    @Test
    void 未配置模型_默认权重需要模型识别_由网关拒绝() throws Exception {
        long jobId = ApiClient.dataId(api.post(token, "/jobs", """
                {"jobName":"业务开发", "companyName":"权重测试公司", "description":"负责业务需求开发",
                 "location":"上海", "salaryMin":10000, "salaryMax":20000, "salaryType":2}
                """));
        doAnswer(invocation -> gateway.generateStructured(invocation.getArgument(0), invocation.getArgument(1),
                invocation.<Class<?>>getArgument(2)))
                .when(testModelGateway).generateStructured(any(), any(), any());

        ApiClient.assertProblem(api.get(token, "/matches/jobs/" + jobId + "/weights"), 428, 2010);

        verify(testModelGateway).generateStructured(any(), any(), any());
        verify(clients, never()).buildUserModel(any(), any());
    }

    @Test
    void 未配置模型_业务前置条件不满足_保留原有错误且不检查配置() throws Exception {
        ApiClient.assertProblem(api.post(token, "/matches/jobs/1", "{}"), 404, 10001);
        ApiClient.assertProblem(api.get(token, "/matches/jobs/1/weights"), 404, 10001);
        long jobId = ApiClient.dataId(api.post(token, "/jobs", """
                {"jobName":"Java 后端开发", "companyName":"前置条件测试公司", "description":"负责业务开发",
                 "location":"上海", "salaryMin":10000, "salaryMax":20000, "salaryType":2}
                """));
        ApiClient.assertProblem(api.post(token, "/matches/jobs/" + jobId, "{}"), 400, 11002);
        ApiClient.assertProblem(api.post(token, "/career-reports/1/polish", "{}"), 404, 12001);
        ApiClient.assertProblem(api.post(token, "/career-reports/1/integrity-check", "{}"), 404, 12001);
        for (String path : List.of("/resumes/import/parse", "/capability-profile/generate")) {
            var file = new MockMultipartFile("file", "resume.pdf", "application/pdf", new byte[0]);
            ApiClient.assertProblem(api.exchange(MockMvcRequestBuilders.multipart(ApiClient.PREFIX + path)
                    .file(file), token, null), 400, 1009);
        }

        verify(configChecker, never()).requireConfig(any());
        verify(testModelGateway, never()).generateStructured(any(), any(), any());
        verify(clients, never()).buildUserModel(any(), any());
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM job_student_matches", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM career_development_reports", Integer.class)).isZero();
    }

    @Test
    void 未配置模型_文本与文件识别接口拒绝_不生成画像或简历() throws Exception {
        for (String path : List.of("/resumes/import/parse", "/capability-profile/generate")) {
            ApiClient.assertProblem(api.post(token, path, "{\"rawText\":\"Java 项目经历\"}"), 428, 2010);
            // 文件内容刻意无法解析，确认配置检查发生在解析之前。
            var file = new MockMultipartFile("file", "resume.pdf", "application/pdf", new byte[]{1, 2, 3});
            ApiClient.assertProblem(api.exchange(MockMvcRequestBuilders.multipart(ApiClient.PREFIX + path)
                    .file(file), token, null), 428, 2010);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM student_capability_profiles", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT (SELECT count(*) FROM educations) + (SELECT count(*) FROM careers)"
                + " + (SELECT count(*) FROM project_experiences) + (SELECT count(*) FROM awards) + (SELECT count(*) FROM skills)",
                Integer.class)).isZero();
        ApiClient.assertProblem(api.post(token, "/career-reports/jobs/1", "{}"), 428, 2010);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM job_student_matches", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM career_development_reports", Integer.class)).isZero();
        verify(testModelGateway, never()).generateStructured(any(), any(), any());
        verify(clients, never()).buildUserModel(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "invalid-model", "invalid-ciphertext"})
    void 会话配置缺失或损坏_返回明确错误_不写入问答及修改标题(String state) throws Exception {
        int status = 428;
        int code = 2010;
        if (!"missing".equals(state)) {
            putConfig("deepseek-flash", "configured-secret");
            status = 400;
            if ("invalid-model".equals(state)) {
                jdbcTemplate.update("UPDATE user_llm_config SET model_code='unsupported' WHERE user_id=?", actor.userId());
                code = 2011;
            } else {
                jdbcTemplate.update("UPDATE user_llm_config SET api_key_ciphertext='damaged-ciphertext' WHERE user_id=?", actor.userId());
                code = 2013;
            }
        }
        long id = createConversation(token);
        var before = jdbcTemplate.queryForMap("SELECT * FROM conversations WHERE id=?", id);
        var response = sendMessage(token, id);
        ApiClient.assertProblem(response, status, code);
        assertThat(response.getResponse().getContentAsString()).doesNotContain("configured-secret", "damaged-ciphertext");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isZero();
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM conversations WHERE id=?", id)).isEqualTo(before);
        verify(testModelGateway, never()).getChatModel(any());
    }

    @Test
    void 其他用户已配置_本人仍然拒绝_他人会话先返回归属错误() throws Exception {
        ApiClient.requireOk(api.put(tokenB, "/users/llm-config", config("deepseek-flash", "other-user-key")));
        long ownId = createConversation(token);
        long otherId = createConversation(tokenB);
        ApiClient.assertProblem(sendMessage(token, ownId), 428, 2010);
        ApiClient.assertProblem(sendMessage(token, otherId), 403, ErrorCode.NO_PERMISSION.getCode());
        verify(configChecker, times(1)).requireConfig(actor);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM messages", Integer.class)).isZero();
        verify(testModelGateway, never()).getChatModel(any());
    }

    @Test
    void 已配置模型_访问他人会话仍拒绝_不进入模型调用() throws Exception {
        putConfig("deepseek-flash", "configured-secret");
        long otherId = createConversation(tokenB);
        ApiClient.assertProblem(sendMessage(token, otherId), 403, ErrorCode.NO_PERMISSION.getCode());
        verify(configChecker, never()).requireConfig(any());
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM messages", Integer.class)).isZero();
        verify(testModelGateway, never()).getChatModel(any());
    }

    @Test
    void 配置通过后会话成功_删除配置后下一轮拒绝_保留原问答() throws Exception {
        putConfig("deepseek-flash", "configured-secret");
        when(testModelGateway.getChatModel(any())).thenReturn(probe);
        when(probe.stream(any(Prompt.class))).thenReturn(Flux.just(
                new ChatResponse(List.of(new Generation(new AssistantMessage("固定回复"))))));
        long id = createConversation(token);
        var response = sendMessage(token, id);
        assertThat(response.getResponse().getStatus()).isEqualTo(200);
        assertThat(response.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("event:delta", "固定回复");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isEqualTo(2);
        ApiClient.requireOk(api.delete(token, "/users/llm-config"));
        ApiClient.assertProblem(sendMessage(token, id), 428, 2010);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isEqualTo(2);
        verify(testModelGateway, times(1)).getChatModel(any());
        verify(clients, never()).buildUserModel(any(), any());
    }

    /**
     * 创建关闭知识检索的测试会话。
     *
     * @param userToken 会话所属用户的令牌
     * @return 持久化的会话编号
     */
    private long createConversation(String userToken) throws Exception {
        return ApiClient.dataId(api.post(userToken, "/conversations",
                "{\"config\":{\"useSystemKnowledge\":false,\"ragDocumentIds\":[]}}"));
    }

    /**
     * 经过真实鉴权与异步分发取得完整会话响应。
     *
     * @param userToken 当前请求用户的令牌
     * @param conversationId 请求会话编号
     * @return 完成后的成功或 Problem Details 响应
     */
    private MvcResult sendMessage(String userToken, long conversationId) throws Exception {
        var result = api.post(userToken, "/messages/chat",
                "{\"conversationId\":" + conversationId + ",\"message\":\"配置检查测试\"}");
        if (result.getRequest().isAsyncStarted()) {
            result.getAsyncResult(5000);
            return mockMvc.perform(asyncDispatch(result)).andReturn();
        }
        return result;
    }

    @Test
    void 配置保存更新删除_接口与模型调用保持一致() throws Exception {
        String absent = ApiClient.requireOk(api.get(token, "/users/llm-config"));
        assertThat(JsonPath.<Boolean>read(absent, "$.data.configured")).isFalse();
        assertThat(JsonPath.<List<String>>read(absent, "$.data.models[*].code"))
                .containsExactly(Arrays.stream(ModelCode.values()).map(ModelCode::code).toArray(String[]::new));

        for (var option : JsonPath.<List<java.util.Map<String, Object>>>read(absent, "$.data.models")) {
            assertThat(option).containsOnlyKeys("code", "displayName");
        }
        ChatModel original = modelReplying("原配置回复");
        ChatModel updated = modelReplying("更新配置回复");
        when(clients.buildUserModel(ModelCode.DEEPSEEK_FLASH, "sk-original-secret")).thenReturn(original);
        when(clients.buildUserModel(ModelCode.QWEN_PLUS, "sk-updated-secret")).thenReturn(updated);

        ApiClient.requireOk(api.put(token, "/users/llm-config", config("deepseek-flash", "sk-original-secret")));
        String saved = ApiClient.requireOk(api.get(token, "/users/llm-config"));
        assertThat(JsonPath.<String>read(saved, "$.data.modelCode")).isEqualTo("deepseek-flash");
        assertThat(JsonPath.<String>read(saved, "$.data.apiKeyMasked")).isEqualTo("sk-****cret");
        assertThat(saved).doesNotContain("sk-original-secret", "apiKeyCiphertext");
        assertThat(JsonPath.<List<String>>read(saved, "$.data.models[*].displayName"))
                .containsExactly(Arrays.stream(ModelCode.values()).map(ModelCode::displayName).toArray(String[]::new));
        verify(clients).buildProbe(ModelCode.DEEPSEEK_FLASH, "sk-original-secret");
        verify(probe).call(ArgumentMatchers.argThat(
                (Prompt prompt) -> "ping".equals(prompt.getUserMessage().getText())));
        assertThat(jdbcTemplate.queryForObject("SELECT api_key_ciphertext FROM user_llm_config WHERE user_id = ?",
                String.class, actor.userId())).isNotBlank().isNotEqualTo("sk-original-secret");
        assertReplies("原配置回复");
        assertReplies("原配置回复");

        ApiClient.requireOk(api.put(token, "/users/llm-config", config("qwen3.8-flash", "sk-updated-secret")));
        assertReplies("更新配置回复");

        ApiClient.requireOk(api.delete(token, "/users/llm-config"));
        ApiClient.requireOk(api.delete(token, "/users/llm-config"));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM user_llm_config WHERE user_id = ?",
                Integer.class, actor.userId())).isZero();
        assertThat(JsonPath.<Boolean>read(ApiClient.requireOk(api.get(token, "/users/llm-config")),
                "$.data.configured")).isFalse();
        assertThatThrownBy(() -> gateway.generate(actor, new ModelRequest("hi", PromptSpec.of("system", java.util.Map.of("context", "")))))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.USER_LLM_NOT_CONFIGURED));
        assertThatThrownBy(() -> gateway.stream(actor, new ModelRequest("hi", PromptSpec.of("system", java.util.Map.of("context", "")))))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.USER_LLM_NOT_CONFIGURED));
    }

    @Test
    void 首次保存探测失败_不建立配置() throws Exception {
        when(probe.call(any(Prompt.class))).thenThrow(new ResourceAccessException("供应商连接超时"));

        ApiClient.assertProblem(api.put(token, "/users/llm-config", config("deepseek-flash", "  probe-secret  ")),
                400, 2014);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM user_llm_config", Integer.class)).isZero();
        verify(clients).buildProbe(ModelCode.DEEPSEEK_FLASH, "probe-secret");
    }

    @Test
    void 替换配置探测失败_保留原配置和模型调用结果() throws Exception {
        ChatModel original = modelReplying("原配置回复");
        when(clients.buildUserModel(ModelCode.DEEPSEEK_FLASH, "original")).thenReturn(original);
        putConfig("deepseek-flash", "original");
        assertReplies("原配置回复");
        var saved = jdbcTemplate.queryForMap("SELECT * FROM user_llm_config WHERE user_id = ?", actor.userId());
        when(probe.call(any(Prompt.class))).thenThrow(new ResourceAccessException("供应商连接超时"));

        ApiClient.assertProblem(api.put(token, "/users/llm-config", config("qwen3.8-flash", "updated")), 400, 2014);

        assertThat(jdbcTemplate.queryForMap("SELECT * FROM user_llm_config WHERE user_id = ?", actor.userId()))
                .isEqualTo(saved);
        assertReplies("原配置回复");
    }

    @Test
    void 配置接口_缺少身份或输入非法_返回既有错误() throws Exception {
        ApiClient.assertProblem(api.get("", "/users/llm-config"), 401, 1002);
        ApiClient.assertProblem(api.put("", "/users/llm-config", config("deepseek-flash", "secret")), 401, 1002);
        ApiClient.assertProblem(api.delete("", "/users/llm-config"), 401, 1002);
        ApiClient.assertProblem(api.put(token, "/users/llm-config", config("invalid", "secret")), 400, 2011);
        for (String modelCode : List.of("qwen3.6-plus", "qwen3.7-max", "deepseek-v4-flash")) {
            ApiClient.assertProblem(api.put(token, "/users/llm-config", config(modelCode, "secret")), 400, 2011);
        }
        ApiClient.assertProblem(api.put(token, "/users/llm-config", config("deepseek-flash", " ")), 400, 1001);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM user_llm_config", Integer.class)).isZero();
    }

    @Test
    void 校验并保存_每用户每分钟最多十次探测() throws Exception {
        for (int index = 0; index < 10; index++) {
            ApiClient.requireOk(api.put(token, "/users/llm-config", config("deepseek-flash", "secret")));
        }
        ApiClient.assertProblem(api.put(token, "/users/llm-config", config("deepseek-flash", "secret")), 429, 1011);
        verify(clients, times(10)).buildProbe(ModelCode.DEEPSEEK_FLASH, "secret");
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM user_llm_config WHERE user_id = ?",
                Integer.class, actor.userId())).isEqualTo(1);
    }

    @Test
    void 用户模型配置_其他用户保存或删除_只影响自己的配置() throws Exception {
        ApiClient.requireOk(api.put(token, "/users/llm-config", """
                {"modelCode":"deepseek-flash","apiKey":"sk-user-a-secret"}
                """));
        String hidden = ApiClient.requireOk(api.get(tokenB, "/users/llm-config"));
        assertThat(JsonPath.<Boolean>read(hidden, "$.data.configured")).isFalse();

        String cipherA = jdbcTemplate.queryForObject(
                "SELECT api_key_ciphertext FROM user_llm_config WHERE user_id = ?", String.class, actor.userId());
        ApiClient.requireOk(api.put(tokenB, "/users/llm-config", """
                {"modelCode":"deepseek-flash","apiKey":"sk-user-b-secret"}
                """));
        ApiClient.requireOk(api.delete(tokenB, "/users/llm-config"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT api_key_ciphertext FROM user_llm_config WHERE user_id = ?", String.class, actor.userId()))
                .isEqualTo(cipherA);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM user_llm_config WHERE user_id = ?", Integer.class, otherUserId)).isZero();
    }

    @Test
    void 配置保存_规范化模型编号并保留创建时间() throws Exception {
        ApiClient.requireOk(api.put(token, "/users/llm-config", config(" DEEPSEEK-FLASH ", "  secret  ")));
        assertThat(jdbcTemplate.queryForObject("SELECT model_code FROM user_llm_config WHERE user_id = ?",
                String.class, actor.userId())).isEqualTo("deepseek-flash");
        jdbcTemplate.update("UPDATE user_llm_config SET created_at = '2020-01-01', updated_at = '2020-01-01' WHERE user_id = ?",
                actor.userId());

        ApiClient.requireOk(api.put(token, "/users/llm-config", config("qwen3.8-flash", "updated")));

        var times = jdbcTemplate.queryForMap("SELECT created_at, updated_at FROM user_llm_config WHERE user_id = ?",
                actor.userId());
        assertThat(times.get("created_at").toString()).startsWith("2020-01-01");
        assertThat(times.get("updated_at").toString()).doesNotStartWith("2020-01-01");
    }

    @Test
    void 配置提交前发生模型调用_提交后模型调用使用新配置() throws Exception {
        ChatModel original = modelReplying("原配置回复");
        ChatModel updated = modelReplying("更新配置回复");
        when(clients.buildUserModel(ModelCode.DEEPSEEK_FLASH, "original")).thenReturn(original);
        when(clients.buildUserModel(ModelCode.QWEN_PLUS, "updated")).thenReturn(updated);
        putConfig("deepseek-flash", "original");
        assertReplies("原配置回复");

        try (var executor = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                putConfig("qwen3.8-flash", "updated");
                try {
                    executor.submit(() -> assertReplies("原配置回复")).get(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new AssertionError("提交前的独立调用未能完成", e);
                }
            });
        }

        assertReplies("更新配置回复");
    }

    @Test
    void 配置保存或删除回滚_保留原配置和模型调用结果() throws Exception {
        ChatModel original = modelReplying("原配置回复");
        when(clients.buildUserModel(ModelCode.DEEPSEEK_FLASH, "original")).thenReturn(original);
        putConfig("deepseek-flash", "original");
        assertReplies("原配置回复");
        String ciphertext = jdbcTemplate.queryForObject(
                "SELECT api_key_ciphertext FROM user_llm_config WHERE user_id = ?", String.class, actor.userId());

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            putConfig("qwen3.8-flash", "updated");
            status.setRollbackOnly();
        });
        assertThat(jdbcTemplate.queryForObject(
                "SELECT api_key_ciphertext FROM user_llm_config WHERE user_id = ?", String.class, actor.userId()))
                .isEqualTo(ciphertext);
        assertReplies("原配置回复");

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            try {
                ApiClient.requireOk(api.delete(token, "/users/llm-config"));
            } catch (Exception e) {
                throw new AssertionError("删除配置请求失败", e);
            }
            status.setRollbackOnly();
        });
        assertThat(jdbcTemplate.queryForObject(
                "SELECT api_key_ciphertext FROM user_llm_config WHERE user_id = ?", String.class, actor.userId()))
                .isEqualTo(ciphertext);
        assertReplies("原配置回复");
    }

    @Test
    void 同用户并发首次保存_均成功并按数据库写入顺序覆盖() throws Exception {
        CountDownLatch firstWritten = new CountDownLatch(1);
        CountDownLatch commitFirst = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                putConfig("deepseek-flash", "first");
                firstWritten.countDown();
                try {
                    assertThat(commitFirst.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }));
            try {
                assertThat(firstWritten.await(10, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> putConfig("qwen3.8-flash", "second"));
                await().atMost(Duration.ofSeconds(10)).until(() -> Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname = current_database() "
                                + "AND wait_event_type = 'Lock' AND query ILIKE '%user_llm_config%')", Boolean.class)));
                commitFirst.countDown();
                first.get(10, TimeUnit.SECONDS);
                second.get(10, TimeUnit.SECONDS);
            } finally {
                commitFirst.countDown();
            }
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM user_llm_config WHERE user_id = ?",
                Integer.class, actor.userId())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT model_code FROM user_llm_config WHERE user_id = ?",
                String.class, actor.userId())).isEqualTo("qwen3.8-flash");
        ChatModel updated = modelReplying("并发保存后的配置回复");
        when(clients.buildUserModel(ModelCode.QWEN_PLUS, "second")).thenReturn(updated);
        assertReplies("并发保存后的配置回复");
    }

    private void putConfig(String modelCode, String apiKey) {
        try {
            ApiClient.requireOk(api.put(token, "/users/llm-config", config(modelCode, apiKey)));
        } catch (Exception e) {
            throw new AssertionError("保存配置请求失败", e);
        }
    }

    private void assertReplies(String expected) {
        realConfigChecker.requireConfig(actor);
        assertThat(gateway.generate(actor, new ModelRequest("hi", PromptSpec.of("system", java.util.Map.of("context", ""))))).isEqualTo(expected);
        assertThat(gateway.stream(actor, new ModelRequest("hi", PromptSpec.of("system", java.util.Map.of("context", ""))))
                .collectList().block(Duration.ofSeconds(10))).containsExactly(expected);
    }

    private static ChatModel modelReplying(String reply) {
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ChatOptions.builder().build());
        ChatResponse response = new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
        when(model.call(any(Prompt.class))).thenReturn(response);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(response));
        return model;
    }

    private static String config(String modelCode, String apiKey) {
        return "{\"modelCode\":\"%s\",\"apiKey\":\"%s\"}".formatted(modelCode, apiKey);
    }
}
