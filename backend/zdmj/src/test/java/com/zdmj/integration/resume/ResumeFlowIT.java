package com.zdmj.integration.resume;

import tools.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.resumeService.dto.ResumeAward;
import com.zdmj.resumeService.dto.ResumeCareer;
import com.zdmj.resumeService.dto.ResumeEducation;
import com.zdmj.resumeService.dto.ResumeProject;
import com.zdmj.resumeService.dto.ResumeSkill;
import com.zdmj.resumeService.service.AwardService;
import com.zdmj.resumeService.service.CareerService;
import com.zdmj.resumeService.service.EducationService;
import com.zdmj.resumeService.service.ProjectExperienceService;
import com.zdmj.resumeService.service.SkillService;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.MutableClock;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import com.zdmj.userAuthService.entity.User;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.assertThat;

@AutoConfigureMockMvc
class ResumeFlowIT extends IntegrationTestBase {

    @Autowired
    private MutableClock clock;

    @Autowired
    private SkillService skillService;

    @Autowired
    private EducationService educationService;

    @Autowired
    private CareerService careerService;

    @Autowired
    private ProjectExperienceService projectExperienceService;

    @Autowired
    private AwardService awardService;

    private final ApiClient api;
    private final TestUsers testUsers;
    private final TestJwt testJwt;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    ResumeFlowIT(DatabaseCleaner databaseCleaner, MockMvc mockMvc, TestUsers testUsers,
            TestJwt testJwt, JdbcTemplate jdbcTemplate) {
        super(databaseCleaner);
        this.api = new ApiClient(mockMvc);
        this.testUsers = testUsers;
        this.testJwt = testJwt;
        this.jdbcTemplate = jdbcTemplate;
    }

    @ParameterizedTest
    @ValueSource(strings = {"/resumes/import/parse", "/capability-profile/generate"})
    void 共用文本请求_超过长度限制_两个入口均拒绝且不写业务数据(String endpoint) throws Exception {
        User user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        String request = "{\"rawText\":\"" + "文".repeat(50001) + "\"}";

        ApiClient.assertProblem(api.post(token, endpoint, request), 400, 1001);

        String content = ApiClient.requireOk(api.get(token, "/resumes/me/content"));
        for (String section : List.of("skills", "educations", "careers", "projects", "awards")) {
            assertThat(JsonPath.<List<?>>read(content, "$.data." + section)).isEmpty();
        }
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM student_capability_profiles WHERE user_id = ?", Long.class, user.getId()))
                .isZero();
    }

    @Test
    void 简历全流程_保存后按用户读取经历和技能() throws Exception {
        User user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);

        String saved = ApiClient.requireOk(api.put(token, "/resumes/import/content", contentJson(null, "Java", "测试大学")));
        assertThat(JsonPath.<String>read(saved, "$.data.skills[0].name")).isEqualTo("Java");
        assertThat(JsonPath.<String>read(saved, "$.data.educations[0].school")).isEqualTo("测试大学");
        assertThat(JsonPath.<String>read(saved, "$.data.educations[0].startDate")).isEqualTo("2020-09-01");
        assertThat(JsonPath.<Integer>read(saved, "$.data.educations[0].degree")).isEqualTo(3);
        assertThat(JsonPath.<String>read(saved, "$.data.careers[0].company")).isEqualTo("测试公司");
        assertThat(JsonPath.<String>read(saved, "$.data.projects[0].name")).isEqualTo("测试项目");
        assertThat(JsonPath.<String>read(saved, "$.data.awards[0].name")).isEqualTo("测试奖项");

        String loaded = ApiClient.requireOk(api.get(token, "/resumes/me/content"));
        assertThat(JsonPath.<String>read(loaded, "$.data.educations[0].school")).isEqualTo("测试大学");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM educations WHERE user_id = ? AND school = '测试大学'", Integer.class, user.getId()))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM skills WHERE user_id = ?", Integer.class, user.getId())).isEqualTo(1);
    }

    @Test
    void 项目栏目_批量新增修改删除_其他栏目保持原值且可清空可选字段() throws Exception {
        User user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        String initial = ApiClient.requireOk(api.put(token, "/resumes/import/content", contentJson(null, "Java", "测试大学")));
        long projectId = JsonPath.<Number>read(initial, "$.data.projects[0].id").longValue();
        jdbcTemplate.update("UPDATE project_experiences SET end_date = '2024-01-01', url = 'https://example.com', tech_stack = '[\"Java\"]'::jsonb, status = 4, lookup_result = '{\"score\":88}'::jsonb WHERE id = ?", projectId);
        var original = jdbcTemplate.queryForMap("SELECT created_at, user_id FROM project_experiences WHERE id = ?", projectId);
        String saved = ApiClient.requireOk(api.put(token, "/resumes/me/projects", """
                {"items":[{"id":%d,"name":"修改项目","startDate":"2023-01-01","role":"开发","description":"描述","contribution":"贡献","techStack":[],"highlights":[]},
                {"name":"新增项目","startDate":"2024-01-01","role":"开发","description":"描述","contribution":"贡献"}]}
                """.formatted(projectId)));
        assertThat(JsonPath.<Integer>read(saved, "$.data.projects.length()")).isEqualTo(2);
        assertThat(JsonPath.<String>read(saved, "$.data.educations[0].school")).isEqualTo("测试大学");
        assertThat(JsonPath.<String>read(saved, "$.data.skills[0].name")).isEqualTo("Java");
        var row = jdbcTemplate.queryForMap("SELECT end_date, url, tech_stack::text, created_at, user_id, status, lookup_result::text FROM project_experiences WHERE id = ?", projectId);
        assertThat(row.get("end_date")).isNull();
        assertThat(row.get("url")).isNull();
        assertThat(row.get("tech_stack")).isEqualTo("[]");
        assertThat(row.get("created_at")).isEqualTo(original.get("created_at"));
        assertThat(row.get("user_id")).isEqualTo(original.get("user_id"));
        assertThat(row.get("status")).isEqualTo(4);
        assertThat(row.get("lookup_result")).isEqualTo("{\"score\": 88}");
        String cleared = ApiClient.requireOk(api.put(token, "/resumes/me/projects", "{\"items\":[]}"));
        assertThat(JsonPath.<Integer>read(cleared, "$.data.projects.length()")).isZero();
        assertThat(JsonPath.<Integer>read(cleared, "$.data.educations.length()")).isEqualTo(1);
    }

    @Test
    void 整体保存_清空教育毕业时间和绩点_数据库与响应一致() throws Exception {
        User user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        String initial = ApiClient.requireOk(api.put(token, "/resumes/import/content", contentJson(null, "Java", "测试大学")));
        long educationId = JsonPath.<Number>read(initial, "$.data.educations[0].id").longValue();
        String changed = contentJson(educationId, "Java", "测试大学").replace("\"2024-06-30\"", "null").replace("\"3.8\"", "null");
        String saved = ApiClient.requireOk(api.put(token, "/resumes/import/content", changed));
        assertThat(JsonPath.<Object>read(saved, "$.data.educations[0].endDate")).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT end_date FROM educations WHERE id = ?", LocalDate.class, educationId)).isNull();
        assertThat(jdbcTemplate.queryForObject("SELECT gpa FROM educations WHERE id = ?", String.class, educationId)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"skills", "educations", "careers", "projects", "awards"})
    void 栏目保存_缺失空值重复编号越权及删除隔离(String section) throws Exception {
        clock.setInstant(Instant.parse("2024-01-01T00:00:00Z"));
        var pair = testUsers.createPair();
        String tokenA = testJwt.authorize(pair.userA());
        String tokenB = testJwt.authorize(pair.userB());
        String seed = contentJson(null, "Java", "测试大学");
        String own = ApiClient.requireOk(api.put(tokenA, "/resumes/import/content", seed));
        String foreign = ApiClient.requireOk(api.put(tokenB, "/resumes/import/content", seed));
        String url = "/resumes/me/" + section;
        for (String invalid : new String[]{"{}", "{\"items\":null}", "{\"items\":[null]}"}) {
            ApiClient.assertProblem(api.put(tokenA, url, invalid), 400, 1001);
        }
        Map<String, Object> item = JsonPath.read(foreign, "$.data." + section + "[0]");
        String one = new ObjectMapper().writeValueAsString(item);
        ApiClient.assertProblem(api.put(tokenA, url, "{\"items\":[" + one + "]}"), 403, 1003);
        ApiClient.assertProblem(api.put(tokenA, url, "{\"items\":[" + one + "," + one + "]}"), 400, 1001);
        String table = switch(section) {
            case "educations" -> "educations"; case "careers" -> "careers";
            case "projects" -> "project_experiences"; case "awards" -> "awards"; default -> "skills";
        };
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM " + table + " WHERE user_id = ?", Integer.class, pair.userA().getId())).isEqualTo(1);
        Map<String, Object> owned = JsonPath.read(own, "$.data." + section + "[0]");
        String field = section.equals("educations") ? "school" : section.equals("careers") ? "company" : "name";
        owned.put(field, "更新记录");
        Map<String, Object> added = new LinkedHashMap<>(owned);
        added.remove("id");
        added.put(field, "首次新增记录");
        var mapper = new ObjectMapper();
        clock.setInstant(Instant.parse("2024-01-01T00:01:00Z"));
        ApiClient.requireOk(api.put(tokenA, url, mapper.writeValueAsString(Map.of("items", List.of(owned, added)))));
        owned.put(field, "再次更新记录");
        added.put(field, "再次新增记录");
        String batch = ApiClient.requireOk(api.put(tokenA, url, mapper.writeValueAsString(Map.of("items", List.of(owned, added)))));
        assertThat(JsonPath.<Integer>read(batch, "$.data." + section + ".length()")).isEqualTo(2);
        assertThat(jdbcTemplate.queryForList("SELECT " + (field.equals("school") ? "school" : field.equals("company") ? "company" : "name") + " FROM " + table + " WHERE user_id = ?", String.class, pair.userA().getId()))
                .containsExactlyInAnyOrder("再次更新记录", "再次新增记录");
        var audit = jdbcTemplate.queryForMap("SELECT created_at, updated_at FROM " + table + " WHERE id = ?", ((Number)owned.get("id")).longValue());
        assertThat(((Timestamp)audit.get("created_at")).toLocalDateTime()).isEqualTo(LocalDateTime.of(2024,1,1,8,0));
        assertThat(((Timestamp)audit.get("updated_at")).toLocalDateTime()).isEqualTo(LocalDateTime.of(2024,1,1,8,1));
        ApiClient.requireOk(api.put(tokenA, url, "{\"items\":[]}"));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM " + table + " WHERE user_id = ?", Integer.class, pair.userA().getId())).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM " + table + " WHERE user_id = ?", Integer.class, pair.userB().getId())).isEqualTo(1);
        ApiClient.assertProblem(api.put(null, url, "{\"items\":[]}"), 401, 1002);
    }

    @Test
    void 栏目保存_删除和新增后数据库失败_整个栏目回滚() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        ApiClient.requireOk(api.put(token, "/resumes/import/content", contentJson(null, "Java", "测试大学")));
        var before = jdbcTemplate.queryForList("SELECT * FROM project_experiences WHERE user_id = ?", user.getId());
        jdbcTemplate.execute("ALTER TABLE project_experiences ADD CONSTRAINT test_reject_resume_project CHECK (name <> '失败项目')");
        try {
            ApiClient.assertProblem(api.put(token, "/resumes/me/projects", """
                    {"items":[{"name":"成功项目","startDate":"2024-01-01","role":"开发","description":"描述","contribution":"贡献"},
                    {"name":"失败项目","startDate":"2024-01-01","role":"开发","description":"描述","contribution":"贡献"}]}
                    """), 500, 1008);
            assertThat(jdbcTemplate.queryForList("SELECT * FROM project_experiences WHERE user_id = ?", user.getId())).isEqualTo(before);
            assertThat(jdbcTemplate.queryForObject("SELECT name FROM skills WHERE user_id = ?", String.class, user.getId())).isEqualTo("Java");
        } finally {
            jdbcTemplate.execute("ALTER TABLE project_experiences DROP CONSTRAINT test_reject_resume_project");
        }
    }

    @Test
    void 导入整体保存_后续栏目数据库失败_全部栏目回滚() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        ApiClient.requireOk(api.put(token, "/resumes/import/content", contentJson(null, "Java", "测试大学")));
        String before = ApiClient.requireOk(api.get(token, "/resumes/me/content"));
        jdbcTemplate.execute("ALTER TABLE awards ADD CONSTRAINT test_reject_resume_award CHECK (name <> '失败奖项')");
        try {
            ApiClient.assertProblem(api.put(token, "/resumes/import/content", contentJson(null, "Python", "新大学").replace("测试奖项", "失败奖项")), 500, 1008);
            String after = ApiClient.requireOk(api.get(token, "/resumes/me/content"));
            assertThat(JsonPath.<Object>read(after, "$.data")).isEqualTo(JsonPath.<Object>read(before, "$.data"));
        } finally {
            jdbcTemplate.execute("ALTER TABLE awards DROP CONSTRAINT test_reject_resume_award");
        }
    }

    @Test
    void 空简历与个人信息_能够独立保存且导入列表必须显式提供() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        String empty = ApiClient.requireOk(api.get(token, "/resumes/me/content"));
        assertThat(JsonPath.<Integer>read(empty, "$.data.skills.length()")).isZero();
        String saved = ApiClient.requireOk(api.put(token, "/resumes/me/personal-info", """
                {"name":" 新姓名 ","phone":""}
                """));
        assertThat(JsonPath.<String>read(saved, "$.data.personalInfo.name")).isEqualTo("新姓名");
        assertThat(JsonPath.<String>read(saved, "$.data.personalInfo.phone")).isEmpty();
        ApiClient.assertProblem(api.put(token, "/resumes/import/content", "{\"skills\":[]}"), 400, 1001);
        ApiClient.assertProblem(api.put(token, "/resumes/import/content", "{\"skills\":null,\"educations\":[],\"careers\":[],\"projects\":[],\"awards\":[]}"), 400, 1001);
        assertThat(api.put(token, "/resumes/me/content", "{}").getResponse().getStatus()).isEqualTo(405);
        assertThat(jdbcTemplate.queryForObject("SELECT name FROM users WHERE id = ?", String.class, user.getId())).isEqualTo("新姓名");
    }

    @ParameterizedTest
    @ValueSource(strings = {"skills", "educations", "careers", "projects", "awards"})
    void 栏目服务独立调用_删除新增后数据库失败_整个栏目回滚(String section) throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        String seed = ApiClient.requireOk(api.put(token, "/resumes/import/content", contentJson(null, "Java", "测试大学")));
        String table = switch (section) {
            case "projects" -> "project_experiences";
            default -> section;
        };
        String field = switch (section) {
            case "educations" -> "school";
            case "careers" -> "company";
            default -> "name";
        };
        var before = jdbcTemplate.queryForList("SELECT * FROM " + table + " WHERE user_id = ? ORDER BY id", user.getId());
        Map<String, Object> first = JsonPath.read(seed, "$.data." + section + "[0]");
        first.remove("id");
        first.put(field, "成功条目");
        var second = new LinkedHashMap<>(first);
        second.put(field, "失败条目");
        var items = List.of(first, second);
        var actor = new CurrentActor(user.getId());
        var mapper = JsonMapper.builder().build();
        jdbcTemplate.execute("ALTER TABLE " + table + " ADD CONSTRAINT test_reject_resume_section CHECK (" + field + " <> '失败条目')");
        try {
            Assertions.assertThatThrownBy(() -> {
                switch (section) {
                    case "skills" -> skillService.replaceAll(actor, items.stream().map(item -> mapper.convertValue(item, ResumeSkill.class)).toList());
                    case "educations" -> educationService.replaceAll(actor, items.stream().map(item -> mapper.convertValue(item, ResumeEducation.class)).toList());
                    case "careers" -> careerService.replaceAll(actor, items.stream().map(item -> mapper.convertValue(item, ResumeCareer.class)).toList());
                    case "projects" -> projectExperienceService.replaceAll(actor, items.stream().map(item -> mapper.convertValue(item, ResumeProject.class)).toList());
                    case "awards" -> awardService.replaceAll(actor, items.stream().map(item -> mapper.convertValue(item, ResumeAward.class)).toList());
                    default -> throw new IllegalArgumentException("未知栏目: " + section);
                }
            }).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(jdbcTemplate.queryForList("SELECT * FROM " + table + " WHERE user_id = ? ORDER BY id", user.getId())).isEqualTo(before);
        } finally {
            jdbcTemplate.execute("ALTER TABLE " + table + " DROP CONSTRAINT test_reject_resume_section");
        }
    }

    private static String contentJson(Long educationId, String skillItem, String school) {
        String educationIdField = educationId == null ? "" : "\"id\":" + educationId + ",";
        return """
                {
                  "skills": [{"name": "%s"}],
                  "educations": [{%s"school": "%s", "major": "计算机", "degree": 3, "startDate": "2020-09-01", "endDate": "2024-06-30", "gpa": "3.8"}],
                  "careers": [{"company": "测试公司", "position": "后端实习生", "startDate": "2023-07-01"}],
                  "projects": [{"name": "测试项目", "startDate": "2023-01-01", "role": "开发", "description": "实现接口", "contribution": "完成后端"}],
                  "awards": [{"name": "测试奖项", "awardDate": "2024-05-01"}]
                }
                """.formatted(skillItem, educationIdField, school);
    }
}
