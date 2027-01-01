package com.zdmj.integration.job;

import com.jayway.jsonpath.JsonPath;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import static org.assertj.core.api.Assertions.assertThat;

@AutoConfigureMockMvc
class JobQueryFlowIT extends IntegrationTestBase {

    private final ApiClient api;
    private final TestUsers testUsers;
    private final TestJwt testJwt;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    JobQueryFlowIT(DatabaseCleaner databaseCleaner, MockMvc mockMvc, TestUsers testUsers,
            TestJwt testJwt, JdbcTemplate jdbcTemplate) {
        super(databaseCleaner);
        this.api = new ApiClient(mockMvc);
        this.testUsers = testUsers;
        this.testJwt = testJwt;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Test
    void 岗位查询_分页筛选与更新时间倒序_每页无重复且详情字段一致() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long newest = createJob(token, "后端工程师", "星云科技", "互联网", 2, 20000, 30000);
        long middle = createJob(token, "测试工程师", "青禾数据", "企业服务", 2, 15000, 25000);
        long oldest = createJob(token, "实习生", "北海制造", "制造业", 1, 200, 400);
        stamp(newest, LocalDateTime.of(2024, 9, 3, 10, 0));
        stamp(middle, LocalDateTime.of(2024, 9, 2, 10, 0));
        stamp(oldest, LocalDateTime.of(2024, 9, 1, 10, 0));

        String page1 = ApiClient.requireOk(api.get(token, "/jobs?page=1&limit=2"));
        String page2 = ApiClient.requireOk(api.get(token, "/jobs?page=2&limit=2"));
        assertThat(JsonPath.<Integer>read(page1, "$.data.total")).isEqualTo(3);
        assertThat(JsonPath.<Integer>read(page1, "$.data.page")).isEqualTo(1);
        assertThat(JsonPath.<Integer>read(page1, "$.data.limit")).isEqualTo(2);
        List<Integer> firstIds = JsonPath.read(page1, "$.data.list[*].id");
        List<Integer> secondIds = JsonPath.read(page2, "$.data.list[*].id");
        assertThat(firstIds).containsExactly((int) newest, (int) middle);
        assertThat(secondIds).containsExactly((int) oldest);
        assertThat(firstIds).doesNotContainAnyElementsOf(secondIds);

        String repeated = ApiClient.requireOk(api.get(token, "/jobs?page=1&limit=2"));
        assertThat(JsonPath.<List<Integer>>read(repeated, "$.data.list[*].id")).containsExactlyElementsOf(firstIds);

        String byName = ApiClient.requireOk(api.get(token, "/jobs?jobName=后端&limit=10"));
        assertThat(JsonPath.<List<String>>read(byName, "$.data.list[*].jobName")).containsExactly("后端工程师");

        String byCompany = ApiClient.requireOk(api.get(token, "/jobs?companyName=星云&limit=10"));
        assertThat(JsonPath.<Integer>read(byCompany, "$.data.total")).isEqualTo(1);

        String byIndustry = ApiClient.requireOk(api.get(token, "/jobs?industries=互联网&limit=10"));
        assertThat(JsonPath.<List<String>>read(byIndustry, "$.data.list[*].jobName")).containsExactly("后端工程师");

        String bySalary = ApiClient.requireOk(api.get(token,
                "/jobs?salaryType=2&filterSalaryMin=18000&filterSalaryMax=32000&limit=10"));
        assertThat(JsonPath.<List<String>>read(bySalary, "$.data.list[*].jobName")).containsExactly("后端工程师");

        String byEmployment = ApiClient.requireOk(api.get(token, "/jobs?employment=INTERN&limit=10"));
        assertThat(JsonPath.<List<String>>read(byEmployment, "$.data.list[*].jobName")).containsExactly("实习生");

        var invalidPage = api.get(token, "/jobs?page=abc");
        ApiClient.assertProblem(invalidPage, 400, 1001);
        assertThat(JsonPath.<String>read(invalidPage.getResponse().getContentAsString(), "$.detail"))
                .contains("page 格式不正确").doesNotContain("abc", "java.lang");

        String detail = ApiClient.requireOk(api.get(token, "/jobs/" + newest));
        assertThat(JsonPath.<String>read(detail, "$.data.jobName")).isEqualTo("后端工程师");
        assertThat(JsonPath.<String>read(detail, "$.data.companyName")).isEqualTo("星云科技");
        assertThat(JsonPath.<String>read(detail, "$.data.location")).isEqualTo("上海");
        assertThat(JsonPath.<Integer>read(detail, "$.data.salaryMin")).isEqualTo(20000);
        assertThat(JsonPath.<List<String>>read(detail, "$.data.keywords")).containsExactly("Java");
        assertThat(JsonPath.<List<String>>read(detail, "$.data.companyIndustries")).containsExactly("互联网");
        assertThat(JsonPath.<List<String>>read(page1, "$.data.list[0].keywords")).containsExactly("Java");
        assertThat(JsonPath.<List<String>>read(page1, "$.data.list[0].companyIndustries"))
                .containsExactly("互联网");
    }

    @Test
    void 岗位多选_同名参数匹配多个选项_我的岗位仅返回本人记录() throws Exception {
        var pair = testUsers.createPair();
        String token = testJwt.authorize(pair.userA());
        long first = createJob(token, "后端开发", "星云科技", "互联网", 2, 16000, 24000);
        long second = createJob(token, "测试开发", "青禾数据", "企业服务", 3, 200000, 300000);
        createJob(token, "产品经理", "蓝天科技", "制造业", 2, 13000, 20000);
        long other = createJob(testJwt.authorize(pair.userB()), "数据分析", "北海科技", "互联网", 2, 13000, 20000);
        jdbcTemplate.update("UPDATE companies SET size = 2, type = 3 WHERE name IN ('星云科技', '北海科技', '蓝天科技')");
        jdbcTemplate.update("UPDATE companies SET size = 4, type = 5 WHERE name = '青禾数据'");

        String params = "?companySizes=2&companySizes=4&fundingTypes=3&fundingTypes=5&industries=互联网&industries=企业服务";
        String all = ApiClient.requireOk(api.get(token, "/jobs" + params));
        assertThat(JsonPath.<List<Integer>>read(all, "$.data.list[*].id"))
                .containsExactlyInAnyOrder((int) first, (int) second, (int) other);
        String mine = ApiClient.requireOk(api.get(token, "/jobs/me" + params));
        assertThat(JsonPath.<List<Integer>>read(mine, "$.data.list[*].id"))
                .containsExactlyInAnyOrder((int) first, (int) second);
        String literal = ApiClient.requireOk(api.get(token, "/jobs/me?industries=[\"互联网\"]"));
        assertThat(JsonPath.<Integer>read(literal, "$.data.total")).isZero();
        String excluded = ApiClient.requireOk(api.get(token, "/jobs?companySizes=1&companySizes=3"));
        assertThat(JsonPath.<Integer>read(excluded, "$.data.total")).isZero();
        String bySize = ApiClient.requireOk(api.get(token, "/jobs/me?companySizes=4"));
        assertThat(JsonPath.<List<Integer>>read(bySize, "$.data.list[*].id")).containsExactly((int) second);
        String byFunding = ApiClient.requireOk(api.get(token, "/jobs/me?fundingTypes=5"));
        assertThat(JsonPath.<List<Integer>>read(byFunding, "$.data.list[*].id")).containsExactly((int) second);
    }

    @Test
    void 岗位筛选_用工类型优先且仅在明确单位时比较薪资() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long month = createJob(token, "后端开发", "星云科技", "互联网", 2, 16000, 24000);
        long year = createJob(token, "测试开发", "青禾数据", "企业服务", 3, 200000, 300000);
        createJob(token, "实习生", "北海制造", "制造业", 1, 200, 400);

        String fullTime = ApiClient.requireOk(api.get(token, "/jobs?employment=FULL_TIME&salaryType=1"));
        assertThat(JsonPath.<List<Integer>>read(fullTime, "$.data.list[*].id"))
                .containsExactlyInAnyOrder((int) month, (int) year);
        String range = ApiClient.requireOk(api.get(token, "/jobs/me?employment=FULL_TIME&filterSalaryMax=30000"));
        assertThat(JsonPath.<List<Integer>>read(range, "$.data.list[*].id")).containsExactly((int) month);
        String minimum = ApiClient.requireOk(api.get(token, "/jobs?employment=FULL_TIME&filterSalaryMin=200000"));
        assertThat(JsonPath.<List<Integer>>read(minimum, "$.data.list[*].id")).containsExactly((int) year);
        String annual = ApiClient.requireOk(api.get(token,
                "/jobs?salaryType=3&filterSalaryMin=200000&filterSalaryMax=300000"));
        assertThat(JsonPath.<List<Integer>>read(annual, "$.data.list[*].id")).containsExactly((int) year);
        String noUnit = ApiClient.requireOk(api.get(token, "/jobs?filterSalaryMin=500000&filterSalaryMax=1"));
        assertThat(JsonPath.<Integer>read(noUnit, "$.data.total")).isEqualTo(3);
        String trimmed = ApiClient.requireOk(api.get(token,
                "/jobs/me?jobName= 后端 &companyName= 星云 &industries= 互联网 "));
        assertThat(JsonPath.<List<Integer>>read(trimmed, "$.data.list[*].id")).containsExactly((int) month);
    }

    @Test
    void 岗位参数绑定_分页使用默认值和上限且非法参数返回校验错误() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        String blank = ApiClient.requireOk(api.get(token, "/jobs?page=&limit="));
        assertThat(JsonPath.<Integer>read(blank, "$.data.page")).isEqualTo(1);
        assertThat(JsonPath.<Integer>read(blank, "$.data.limit")).isEqualTo(20);
        String capped = ApiClient.requireOk(api.get(token, "/jobs/me?page=0&limit=500"));
        assertThat(JsonPath.<Integer>read(capped, "$.data.page")).isEqualTo(1);
        assertThat(JsonPath.<Integer>read(capped, "$.data.limit")).isEqualTo(100);
        String hexadecimal = ApiClient.requireOk(api.get(token, "/jobs?page=0x10"));
        assertThat(JsonPath.<Integer>read(hexadecimal, "$.data.page")).isEqualTo(16);
        for (String query : List.of("limit=1.5", "employment=temp", "salaryType=0", "salaryType=4", "filterSalaryMin=x",
                "companySizes=1&companySizes=abc", "fundingTypes=2.5",
                "employment=INTERN&filterSalaryMin=300&filterSalaryMax=200")) {
            ApiClient.assertProblem(api.get(token, "/jobs/me?" + query), 400, 1001);
        }
    }

    @Test
    void 岗位查询_小写枚举和整数JSON数组_两个入口均返回参数错误() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        for (String path : List.of("/jobs", "/jobs/me")) {
            for (String query : List.of("employment=intern", "employment=full_time",
                    "companySizes=[2,4]", "fundingTypes=[3,5]")) {
                ApiClient.assertProblem(api.get(token, path + "?" + query), 400, 1001);
            }
        }
    }

    @Test
    void 我的岗位_只返回当前用户岗位_全量列表继续展示全部岗位() throws Exception {
        var pair = testUsers.createPair();
        String tokenA = testJwt.authorize(pair.userA());
        String tokenB = testJwt.authorize(pair.userB());
        long first = createJob(tokenA, "后端工程师", "星云科技", "互联网", 2, 20000, 30000);
        long second = createJob(tokenA, "测试工程师", "青禾数据", "企业服务", 2, 15000, 25000);
        long other = createJob(tokenB, "前端工程师", "北海科技", "互联网", 2, 18000, 28000);

        String mine = ApiClient.requireOk(api.get(tokenA, "/jobs/me?page=1&limit=10"));
        assertThat(JsonPath.<Integer>read(mine, "$.data.total")).isEqualTo(2);
        assertThat(JsonPath.<List<Integer>>read(mine, "$.data.list[*].id"))
                .containsExactlyInAnyOrder((int) first, (int) second);
        assertThat(JsonPath.<List<Number>>read(mine, "$.data.list[*].userId"))
                .allMatch(value -> value.longValue() == pair.userA().getId());

        String filtered = ApiClient.requireOk(api.get(tokenA, "/jobs/me?jobName=后端&limit=10"));
        assertThat(JsonPath.<List<Integer>>read(filtered, "$.data.list[*].id")).containsExactly((int) first);

        String all = ApiClient.requireOk(api.get(tokenA, "/jobs?limit=10"));
        assertThat(JsonPath.<Integer>read(all, "$.data.total")).isEqualTo(3);
        assertThat(JsonPath.<List<Integer>>read(all, "$.data.list[*].id"))
                .containsExactlyInAnyOrder((int) first, (int) second, (int) other);

        String detail = ApiClient.requireOk(api.get(tokenB, "/jobs/" + first));
        assertThat(JsonPath.<Number>read(detail, "$.data.userId").longValue()).isEqualTo(pair.userA().getId());

        var unauthorized = api.perform(MockMvcRequestBuilders.get(ApiClient.PREFIX + "/jobs/me")).andReturn();
        ApiClient.assertProblem(unauthorized, 401, 1002);
    }

    @Test
    void 匹配列表_构造映射保留分数精度与时间_仅返回当前用户记录() throws Exception {
        var pair = testUsers.createPair();
        String token = testJwt.authorize(pair.userA());
        long jobId = createJob(token, "后端工程师", "星云科技", "互联网", 2, 20000, 30000);
        var updatedAt = LocalDateTime.of(2024, 9, 3, 10, 0);
        Long matchId = jdbcTemplate.queryForObject("""
                INSERT INTO job_student_matches
                    (user_id, job_id, overall_score, key_skill_match_rate, summary, updated_at)
                VALUES (?, ?, 83, 0.8125, '适合投递', ?) RETURNING id
                """, Long.class, pair.userA().getId(), jobId, Timestamp.valueOf(updatedAt));
        jdbcTemplate.update("""
                INSERT INTO job_student_matches (user_id, job_id, overall_score, summary)
                VALUES (?, ?, 60, '其他用户结果')
                """, pair.userB().getId(), jobId);

        String response = ApiClient.requireOk(api.get(token, "/matches?page=1&limit=20"));

        assertThat(JsonPath.<Integer>read(response, "$.data.total")).isEqualTo(1);
        assertThat(JsonPath.<Number>read(response, "$.data.list[0].id").longValue()).isEqualTo(matchId);
        assertThat(JsonPath.<Number>read(response, "$.data.list[0].jobId").longValue()).isEqualTo(jobId);
        assertThat(JsonPath.<String>read(response, "$.data.list[0].jobName")).isEqualTo("后端工程师");
        assertThat(JsonPath.<String>read(response, "$.data.list[0].companyName")).isEqualTo("星云科技");
        assertThat(JsonPath.<Integer>read(response, "$.data.list[0].overallScore")).isEqualTo(83);
        assertThat(JsonPath.<Number>read(response, "$.data.list[0].keySkillMatchRate").doubleValue())
                .isEqualTo(0.8125);
        assertThat(JsonPath.<String>read(response, "$.data.list[0].summary")).isEqualTo("适合投递");
        assertThat(JsonPath.<String>read(response, "$.data.list[0].updatedAt"))
                .isEqualTo("2024-09-03T10:00:00");
    }

    private long createJob(String token, String jobName, String companyName, String industry, int salaryType,
            int salaryMin, int salaryMax) throws Exception {
        String json = """
                {
                  "jobName": "%s",
                  "companyName": "%s",
                  "companyIndustries": ["%s"],
                  "description": "负责%s相关工作",
                  "location": "上海",
                  "salaryMin": %d,
                  "salaryMax": %d,
                  "salaryType": %d,
                  "keywords": ["Java"]
                }
                """.formatted(jobName, companyName, industry, jobName, salaryMin, salaryMax, salaryType);
        return ApiClient.dataId(api.post(token, "/jobs", json));
    }

    private void stamp(long jobId, LocalDateTime updatedAt) {
        int rows = jdbcTemplate.update("UPDATE jobs SET updated_at = ? WHERE id = ?",
                Timestamp.valueOf(updatedAt), jobId);
        if (rows != 1) {
            throw new IllegalStateException("更新岗位时间失败: " + jobId);
        }
    }
}
