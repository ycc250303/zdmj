package com.zdmj.integration.profile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.zdmj.aiService.api.ModelGateway;
import com.zdmj.aiService.api.ModelRequest;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.resumeService.api.StudentCapabilityScoreDetail;
import com.zdmj.resumeService.api.StudentProfileReader;
import com.zdmj.resumeService.dto.CapabilityProfileGenerateRequest;
import com.zdmj.resumeService.dto.StudentCapabilityProfileResponse;
import com.zdmj.resumeService.entity.StudentCapabilityProfile;
import com.zdmj.resumeService.mapper.StudentCapabilityProfileMapper;
import com.zdmj.resumeService.service.StudentCapabilityProfileService;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.ExternalAiStubConfig;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.MutableClock;
import com.zdmj.testsupport.TestContainers;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 使用真实数据库和 HTTP 入口验证画像生成期间的版本竞争。 */
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ProfileCasIT extends IntegrationTestBase {

    @MockitoSpyBean(name = "testModelGateway")
    private ModelGateway modelGateway;

    @MockitoSpyBean
    private StudentCapabilityProfileMapper profileMapper;

    @Autowired
    private StudentCapabilityProfileService profileService;
    @Autowired
    private StudentProfileReader profileReader;
    @Autowired
    private TransactionTemplate transactions;
    @Autowired
    private MutableClock clock;

    private final ApiClient api;
    private final TestUsers users;
    private final TestJwt jwt;
    private final JdbcTemplate jdbc;

    @Autowired
    ProfileCasIT(DatabaseCleaner cleaner, MockMvc mvc, TestUsers users, TestJwt jwt, JdbcTemplate jdbc) {
        super(cleaner);
        this.api = new ApiClient(mvc);
        this.users = users;
        this.jwt = jwt;
        this.jdbc = jdbc;
    }

    @ParameterizedTest(name = "已有画像={0}，阻塞方向识别={1}，文件入口={2}")
    @CsvSource({"false,false,false", "true,false,false", "false,true,false", "true,true,false",
            "false,false,true", "true,false,true"})
    void 同一版本并发分析_后完成的旧请求返回冲突且保留新结果(boolean existing, boolean blockDetection,
            boolean upload) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        if (existing) {
            ApiClient.requireOk(generate(token, "Java Spring Boot MySQL Redis 初始简历"));
        }
        var modelEntered = new CountDownLatch(1);
        var releaseModel = new CountDownLatch(1);
        String oldText = blockDetection ? "旧请求的研究与写作经历" : "Java Spring Boot MySQL Redis 旧请求";
        var oldModelCalls = new AtomicInteger();
        doAnswer(call -> {
            ModelRequest request = call.getArgument(1);
            Class<?> resultType = call.getArgument(2);
            boolean profileCall = resultType == StudentCapabilityProfileResponse.class;
            if (request.message().contains("旧请求")) {
                oldModelCalls.incrementAndGet();
            }
            if (request.message().contains("旧请求") && (blockDetection != profileCall)) {
                modelEntered.countDown();
                assertThat(releaseModel.await(20, TimeUnit.SECONDS)).as("等待新请求保存").isTrue();
            }
            Object result = call.callRealMethod();
            if (result instanceof StudentCapabilityProfileResponse response) {
                response.setProfessionalSkills(request.message().contains("旧请求") ? "旧分析结果" : "新分析结果");
                response.setStrengths(List.of(request.message().contains("旧请求") ? "旧优势" : "新优势"));
                response.setSummary(request.message().contains("旧请求") ? "旧评价" : "新评价");
            }
            return result;
        }).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());

        var executor = Executors.newSingleThreadExecutor();
        try {
            var stale = executor.submit(() -> upload ? upload(token, oldText) : generate(token, oldText));
            assertThat(modelEntered.await(20, TimeUnit.SECONDS)).as("旧请求进入远程模型").isTrue();
            ApiClient.requireOk(generate(token, "Java Spring Boot MySQL Redis 新请求"));
            releaseModel.countDown();
            var conflict = stale.get(20, TimeUnit.SECONDS);
            ApiClient.assertProblem(conflict, 409, 3015);
            String traceId = JsonPath.read(conflict.getResponse().getContentAsString(), "$.traceId");
            assertThat(traceId).matches("[0-9a-f]{32}");
            assertThat(conflict.getResponse().getHeader("X-Trace-Id")).isEqualTo(traceId);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM student_capability_profiles WHERE user_id = ?",
                    Integer.class, owner.getId())).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT revision FROM student_capability_profiles WHERE user_id = ?",
                    Long.class, owner.getId())).isEqualTo(existing ? 2L : 1L);
            String current = ApiClient.requireOk(api.get(token, "/capability-profile/current"));
            assertThat(JsonPath.<String>read(current, "$.data.professionalSkills")).isEqualTo("新分析结果");
            assertThat(JsonPath.<List<String>>read(current, "$.data.strengths")).containsExactly("新优势");
            assertThat(JsonPath.<String>read(current, "$.data.summary")).isEqualTo("新评价");
            assertThat(ExternalAiStubConfig.modelTransactionObservations()).isNotEmpty().containsOnly(false);
            assertThat(oldModelCalls.get()).isEqualTo(blockDetection ? 2 : 1);
        } finally {
            releaseModel.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void 优势和整体评价_生成后再次查询保留内容_更新支持空数组和清空() throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        var result = new StudentCapabilityProfileResponse();
        result.setStrengths(List.of("项目中使用 Redis 缓存", "能够解释\"并发控制\"方案"));
        result.setSummary("具备后端开发基础\n建议补充性能指标");
        doAnswer(call -> result).when(modelGateway).generateStructured(any(), any(),
                ArgumentMatchers.eq(StudentCapabilityProfileResponse.class));
        var json = new ObjectMapper();
        for (int round = 0; round < 4; round++) {
            if (round == 1) {
                result.setStrengths(List.of("更新后的项目优势"));
                result.setSummary("更新后的整体评价");
            } else if (round == 2) {
                result.setStrengths(List.of());
                result.setSummary("");
            } else if (round == 3) {
                result.setStrengths(null);
                result.setSummary(null);
            }
            String generated = ApiClient.requireOk(generate(token, "Java Spring Boot MySQL Redis"));
            String queried = ApiClient.requireOk(api.get(token, "/capability-profile/current"));
            assertThat(json.readTree(queried).get("data")).isEqualTo(json.readTree(generated).get("data"));
            assertThat(json.readTree(queried).at("/data/strengths")).isEqualTo(json.valueToTree(result.getStrengths()));
            assertThat(json.readTree(queried).at("/data/summary")).isEqualTo(json.valueToTree(result.getSummary()));
            var saved = jdbc.queryForMap("SELECT strengths::text, summary, revision FROM student_capability_profiles WHERE user_id = ?",
                    owner.getId());
            assertThat(saved.get("summary")).isEqualTo(result.getSummary());
            assertThat(saved.get("revision")).isEqualTo(round + 1L);
            assertThat(saved.get("strengths") == null ? json.nullNode() : json.readTree((String) saved.get("strengths")))
                    .isEqualTo(json.valueToTree(result.getStrengths()));
            var snapshot = profileService.getCurrentUserProfile(new CurrentActor(owner.getId()));
            assertThat(snapshot.getStrengths()).isEqualTo(result.getStrengths());
            assertThat(snapshot.getSummary()).isEqualTo(result.getSummary());
            assertThat(json.<JsonNode>valueToTree(
                    profileReader.findCurrentProfile(new CurrentActor(owner.getId()))))
                    .isEqualTo(json.readTree(queried).get("data"));
        }
    }

    @Test
    void 再次分析_完整清空可空字段_保留编号归属创建时间并递增版本() throws Exception {
        var pair = users.createPair();
        String token = jwt.authorize(pair.userA());
        clock.setInstant(Instant.parse("2026-11-29T02:00:00Z"));
        doAnswer(call -> {
            var response = (StudentCapabilityProfileResponse) call.callRealMethod();
            response.setProfessionalSkills("专业技能");
            response.setHonorsAndAwards("获奖经历");
            response.setInnovationAbility("创新能力");
            response.setLearningAbility("学习能力");
            response.setPressureResistance("抗压能力");
            response.setCommunicationAbility("沟通能力");
            response.setPracticalAbility("实习能力");
            response.setScoreDetail(new StudentCapabilityScoreDetail(20, 10, 5, 5, 5));
            response.setSuggestions(List.of());
            response.setStrengths(List.of("项目实践"));
            response.setSummary("具备后端开发基础");
            return response;
        }).when(modelGateway).generateStructured(any(), any(), ArgumentMatchers.eq(StudentCapabilityProfileResponse.class));
        ApiClient.requireOk(generate(token, "Java Spring Boot MySQL Redis"));
        var before = jdbc.queryForMap("SELECT * FROM student_capability_profiles WHERE user_id = ?", pair.userA().getId());
        assertThat(before.get("revision")).isEqualTo(1L);
        assertThat(before.get("competitiveness_score")).isEqualTo(45);
        clock.setInstant(Instant.parse("2026-11-29T03:00:00Z"));
        doAnswer(call -> new StudentCapabilityProfileResponse()).when(modelGateway)
                .generateStructured(any(), any(), ArgumentMatchers.eq(StudentCapabilityProfileResponse.class));
        var body = ApiClient.requireOk(upload(token, "Java Spring Boot MySQL Redis"));
        assertThat(JsonPath.<Object>read(body, "$.data.professionalSkills")).isNull();
        var after = jdbc.queryForMap("SELECT * FROM student_capability_profiles WHERE user_id = ?", pair.userA().getId());
        assertThat(after).containsEntry("revision", 2L).containsEntry("competitiveness_score", 0)
                .containsEntry("id", before.get("id")).containsEntry("user_id", before.get("user_id"))
                .containsEntry("created_at", before.get("created_at"));
        assertThat(after.get("updated_at")).isEqualTo(Timestamp.valueOf("2026-11-29 11:00:00"));
        for (String column : List.of("professional_skills", "honors_and_awards", "innovation_ability",
                "learning_ability", "pressure_resistance", "communication_ability", "practical_ability",
                "score_detail", "suggestions", "strengths", "summary")) {
            assertThat(after.get(column)).as(column).isNull();
        }
        var unauthorized = new StudentCapabilityProfile();
        unauthorized.setId(((Number) after.get("id")).longValue());
        unauthorized.setUserId(pair.userB().getId());
        assertThat(profileMapper.replaceIfRevision(unauthorized, 2L)).isZero();
        unauthorized.setUserId(pair.userA().getId());
        assertThat(profileMapper.replaceIfRevision(unauthorized, 1L)).isZero();
        unauthorized.setId(unauthorized.getId() + 1);
        assertThat(profileMapper.replaceIfRevision(unauthorized, 2L)).isZero();
        assertThat(jdbc.queryForMap("SELECT * FROM student_capability_profiles WHERE user_id = ?", pair.userA().getId()))
                .isEqualTo(after);
        assertThat(JsonPath.<Object>read(ApiClient.requireOk(api.get(jwt.authorize(pair.userB()),
                "/capability-profile/current/query")), "$.data")).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 实际写入后的不变量检查失败_回滚画像内容和版本(boolean existing) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        if (existing) {
            ApiClient.requireOk(generate(token, "Java Spring Boot MySQL Redis"));
        }
        var before = jdbc.queryForList("SELECT * FROM student_capability_profiles");
        doAnswer(call -> {
            var response = new StudentCapabilityProfileResponse();
            response.setStrengths(List.of("待保存优势"));
            response.setSummary("待保存评价");
            return response;
        }).when(modelGateway).generateStructured(any(), any(),
                ArgumentMatchers.eq(StudentCapabilityProfileResponse.class));
        if (existing) {
            doAnswer(call -> { call.callRealMethod(); return 2; }).when(profileMapper)
                    .replaceIfRevision(any(), ArgumentMatchers.anyLong());
        } else {
            doAnswer(call -> {
                call.callRealMethod();
                call.<StudentCapabilityProfile>getArgument(0).setId(null);
                return 1;
            }).when(profileMapper).insertIfAbsent(any());
        }
        var result = generate(token, "Java Spring Boot MySQL Redis 更新简历");
        assertThat(result.getResponse().getStatus()).isEqualTo(500);
        assertThat(jdbc.queryForList("SELECT * FROM student_capability_profiles")).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 生成入口拒绝外层事务_模型没有被调用(boolean upload) {
        var actor = new CurrentActor(users.createPair().userA().getId());
        assertThrows(IllegalTransactionStateException.class, () -> transactions.executeWithoutResult(status -> {
            if (upload) {
                profileService.generateProfile(actor, textFile("Java Spring Boot MySQL Redis"));
            } else {
                profileService.generateProfile(actor, new CapabilityProfileGenerateRequest("Java Spring Boot MySQL Redis"));
            }
        }));
        verify(modelGateway, never()).generateStructured(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 字段迁移_兼容未建字段和已有字段_保留历史内容且允许重复执行(boolean existing) throws Exception {
        var postgres = TestContainers.POSTGRES;
        var migration = Files.readString(Path.of(System.getProperty("zdmj.repo.root"))
                .resolve("sql/migrations/20261129_add_student_profile_strengths_and_summary.sql"));
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(),
                postgres.getUsername(), postgres.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE TEMP TABLE student_capability_profiles (id BIGINT, professional_skills TEXT) ");
            if (existing) {
                statement.execute("ALTER TABLE student_capability_profiles ADD COLUMN strengths JSONB DEFAULT '[]'::jsonb, ADD COLUMN summary TEXT");
                statement.execute("INSERT INTO student_capability_profiles VALUES (1, '历史技能', '[\"历史优势\"]', '历史评价')");
            } else {
                statement.execute("INSERT INTO student_capability_profiles VALUES (1, '历史技能')");
            }
            statement.execute(migration);
            statement.execute(migration);
            try (var row = statement.executeQuery("SELECT id, professional_skills, strengths::text, summary FROM student_capability_profiles")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getLong(1)).isEqualTo(1);
                assertThat(row.getString(2)).isEqualTo("历史技能");
                assertThat(row.getString(3)).isEqualTo(existing ? "[\"历史优势\"]" : null);
                assertThat(row.getString(4)).isEqualTo(existing ? "历史评价" : null);
                assertThat(row.next()).isFalse();
            }
            statement.execute("INSERT INTO student_capability_profiles (id) VALUES (2)");
            try (var row = statement.executeQuery("SELECT strengths, summary FROM student_capability_profiles WHERE id=2")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getObject(1)).isNull();
                assertThat(row.getObject(2)).isNull();
            }
        }
    }

    @Test
    void 字段迁移_已有类型不兼容_立即终止且整体回滚() throws Exception {
        var postgres = TestContainers.POSTGRES;
        var migration = Files.readString(Path.of(System.getProperty("zdmj.repo.root"))
                .resolve("sql/migrations/20261129_add_student_profile_strengths_and_summary.sql"));
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(),
                postgres.getUsername(), postgres.getPassword()); var statement = connection.createStatement()) {
            statement.execute("CREATE TEMP TABLE student_capability_profiles (id BIGINT, strengths TEXT)");
            assertThrows(SQLException.class, () -> statement.execute(migration));
            statement.execute("ROLLBACK");
            try (var row = statement.executeQuery("SELECT count(*) FROM pg_attribute WHERE attrelid='pg_temp.student_capability_profiles'::regclass AND attname='summary'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getInt(1)).isZero();
            }
        }
    }

    private MvcResult upload(String token, String text) throws Exception {
        return api.exchange(MockMvcRequestBuilders.multipart(ApiClient.PREFIX + "/capability-profile/generate")
                .file(textFile(text)), token, null);
    }

    private MockMultipartFile textFile(String text) {
        return new MockMultipartFile("file", "resume.txt", "text/plain", text.getBytes(StandardCharsets.UTF_8));
    }

    private MvcResult generate(String token, String text) throws Exception {
        return api.post(token, "/capability-profile/generate", "{\"rawText\":\"" + text + "\"}");
    }
}
