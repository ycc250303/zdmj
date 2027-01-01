package com.zdmj.integration.profile;

import tools.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.resumeService.service.StudentCapabilityProfileService;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.ExternalAiStubConfig;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import com.zdmj.userAuthService.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import static org.assertj.core.api.Assertions.assertThat;

/** 验证学生画像保存方向与提示词，以及缺少学生画像时匹配不会调用模型。 */
@AutoConfigureMockMvc
class ProfilePromptFlowIT extends IntegrationTestBase {

    @Autowired
    private StudentCapabilityProfileService profileReader;

    @Autowired
    private ObjectMapper objectMapper;

    private final ApiClient api;
    private final TestUsers testUsers;
    private final TestJwt testJwt;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    ProfilePromptFlowIT(DatabaseCleaner databaseCleaner, MockMvc mockMvc, TestUsers testUsers,
            TestJwt testJwt, JdbcTemplate jdbcTemplate) {
        super(databaseCleaner);
        this.api = new ApiClient(mockMvc);
        this.testUsers = testUsers;
        this.testJwt = testJwt;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Test
    void 人岗匹配_学生画像缺失_不调用模型且不写入匹配() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long jobId = ApiClient.dataId(api.post(token, "/jobs", """
                {"jobName":"后端工程师","companyName":"测试企业","description":"Java 开发",
                 "location":"上海","salaryType":2,"salaryMin":10000,"salaryMax":20000}
                """));
        ExternalAiStubConfig.clearModelTransactionObservations();

        ApiClient.assertProblem(api.post(token, "/matches/jobs/" + jobId, "{}"), 400, 11002);

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM job_student_matches", Integer.class)).isZero();
        assertThat(ExternalAiStubConfig.modelTransactionObservations()).isEmpty();
    }

    @Test
    void 简历画像_关键词识别后_保存规范方向与专属提示词() throws Exception {
        var users = testUsers.createPair();
        User owner = users.userA();
        String token = testJwt.authorize(owner);
        MvcResult generated = api.post(token, "/capability-profile/generate",
                "{\"rawText\":\"Java Spring Boot MySQL Redis 项目经验\"}");
        var generatedProfile = objectMapper.readTree(ApiClient.requireOk(generated)).get("data");
        assertThat(generatedProfile.get("professionalSkills").asString()).isEqualTo("Java 简历能力");
        assertThat(generatedProfile.get("targetRoleType").asString()).isEqualTo("java-backend");
        assertThat(generatedProfile.get("competitivenessScore").intValue()).isZero();
        assertThat(generatedProfile.has("revision")).isFalse();
        assertThat(generatedProfile.has("id")).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT target_role_type FROM student_capability_profiles WHERE user_id = ?", String.class, owner.getId()))
                .isEqualTo("java-backend");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT prompt_name FROM student_capability_profiles WHERE user_id = ?", String.class, owner.getId()))
                .isEqualTo("resume-analysis/java-backend");
        String body = ApiClient.requireOk(api.get(token, "/capability-profile/current/query"));
        assertThat(JsonPath.<String>read(body, "$.data.professionalSkills")).isEqualTo("Java 简历能力");
        assertThat(objectMapper.readTree(body).get("data")).isEqualTo(generatedProfile);
        var snapshot = profileReader.findVersionedProfile(new CurrentActor(owner.getId())).profile();
        assertThat(objectMapper.readTree(objectMapper.writeValueAsString(snapshot)))
                .isEqualTo(objectMapper.readTree(body).get("data"));
        var other = users.userB();
        assertThat(profileReader.findVersionedProfile(new CurrentActor(other.getId()))).isNull();
    }
}
