package com.zdmj.integration.career;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import com.jayway.jsonpath.JsonPath;
import com.zdmj.careerReportService.dto.CareerReportUpdateRequest;
import com.zdmj.careerReportService.mapper.CareerDevelopmentReportMapper;
import com.zdmj.careerReportService.service.CareerDevelopmentReportService;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.ExternalAiStubConfig;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/** 通过 HTTP、真实数据库和有界模型屏障验证四类报告写入的版本竞争。 */
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CareerReportCasIT extends IntegrationTestBase {
    @MockitoSpyBean(name = "testModelGateway") private ModelGateway modelGateway;
    @MockitoSpyBean private CareerDevelopmentReportMapper reportMapper;
    @Autowired private CareerDevelopmentReportService reports;
    @Autowired private TransactionTemplate transactions;
    private final ApiClient api;
    private final TestUsers users;
    private final TestJwt jwt;
    private final JdbcTemplate jdbc;

    @Autowired
    CareerReportCasIT(DatabaseCleaner cleaner, MockMvc mvc, TestUsers users, TestJwt jwt, JdbcTemplate jdbc) {
        super(cleaner);
        this.api = new ApiClient(mvc);
        this.users = users;
        this.jwt = jwt;
        this.jdbc = jdbc;
    }

    @ParameterizedTest
    @ValueSource(strings = {"generate", "polish", "integrity-check"})
    void 模型期间手工修改_旧结果拒绝保存_保留新正文与质量字段(String operation) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        long report = ApiClient.dataId(api.post(token, "/career-reports/jobs/" + job, "{}"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            ModelRequest request = call.getArgument(1);
            if (request.prompt().name().equals("career-report/" + operation)) {
                entered.countDown();
                assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return call.callRealMethod();
        }).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());
        var executor = Executors.newSingleThreadExecutor();
        try {
            var stale = executor.submit(() -> invoke(token, job, report, operation));
            assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
            ApiClient.requireOk(api.put(token, "/career-reports/" + report, manual(1)));
            var committed = jdbc.queryForMap("SELECT * FROM career_development_reports WHERE id=?", report);
            release.countDown();
            ApiClient.assertProblem(stale.get(20, TimeUnit.SECONDS), 409, 12005);
            assertThat(jdbc.queryForMap("SELECT * FROM career_development_reports WHERE id=?", report)).isEqualTo(committed);
            assertThat(committed.get("revision")).isEqualTo(2L);
            assertThat(ExternalAiStubConfig.modelTransactionObservations()).containsOnly(false);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 首次与已有报告并发生成_只允许一个预期版本保存(boolean existing) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        if (existing) ApiClient.requireOk(api.post(token, "/career-reports/jobs/" + job, "{}"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        doAnswer(call -> {
            ModelRequest request = call.getArgument(1);
            if (request.prompt().name().equals("career-report/generate") && first.compareAndSet(true, false)) {
                entered.countDown();
                assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return call.callRealMethod();
        }).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());
        var executor = Executors.newSingleThreadExecutor();
        try {
            var stale = executor.submit(() -> api.post(token, "/career-reports/jobs/" + job, "{}"));
            assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
            ApiClient.requireOk(api.post(token, "/career-reports/jobs/" + job, "{}"));
            var committed = jdbc.queryForList("SELECT * FROM career_development_reports");
            release.countDown();
            ApiClient.assertProblem(stale.get(20, TimeUnit.SECONDS), 409, 12005);
            assertThat(jdbc.queryForList("SELECT * FROM career_development_reports")).isEqualTo(committed);
            assertThat(committed).hasSize(1);
            assertThat(committed.getFirst().get("revision")).isEqualTo(existing ? 2L : 1L);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"profile", "job", "company", "match", "deletedProfile", "deletedJob", "deletedMatch"})
    void 报告生成期间上游输入变化_拒绝保存且保留原报告(String change) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        ApiClient.requireOk(api.post(token, "/career-reports/jobs/" + job, "{}"));
        var before = jdbc.queryForList("SELECT * FROM career_development_reports");
        doAnswer(call -> {
            ModelRequest request = call.getArgument(1);
            if (request.prompt().name().equals("career-report/generate")) {
                switch (change) {
                    case "profile" -> jdbc.update("UPDATE student_capability_profiles SET revision=revision+1 WHERE user_id=?", owner.getId());
                    case "job" -> jdbc.update("UPDATE jobs SET description='新岗位' WHERE id=?", job);
                    case "company" -> jdbc.update("UPDATE companies SET size=999 WHERE id=(SELECT company_id FROM jobs WHERE id=?)", job);
                    case "match" -> jdbc.update("UPDATE job_student_matches SET revision=revision+1 WHERE user_id=?", owner.getId());
                    case "deletedProfile" -> jdbc.update("DELETE FROM student_capability_profiles WHERE user_id=?", owner.getId());
                    case "deletedJob" -> jdbc.update("DELETE FROM jobs WHERE id=?", job);
                    case "deletedMatch" -> jdbc.update("DELETE FROM job_student_matches WHERE user_id=?", owner.getId());
                    default -> throw new IllegalArgumentException(change);
                }
            }
            return call.callRealMethod();
        }).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());
        ApiClient.assertProblem(api.post(token, "/career-reports/jobs/" + job, "{}"), 409, 12005);
        assertThat(jdbc.queryForList("SELECT * FROM career_development_reports")).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"profile", "job", "legacy"})
    void 已有匹配来源过期或未知_报告模型调用前拒绝生成(String change) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        ApiClient.requireOk(api.post(token, "/career-reports/jobs/" + job, "{}"));
        var before = jdbc.queryForList("SELECT * FROM career_development_reports");
        switch (change) {
            case "profile" -> jdbc.update("UPDATE student_capability_profiles SET revision=revision+1 WHERE user_id=?", owner.getId());
            case "job" -> jdbc.update("UPDATE jobs SET description='新岗位' WHERE id=?", job);
            case "legacy" -> jdbc.update("UPDATE job_student_matches SET input_fingerprint=NULL WHERE job_id=?", job);
            default -> throw new IllegalArgumentException(change);
        }
        var called = new AtomicBoolean();
        doAnswer(call -> { called.set(true); return call.callRealMethod(); })
                .when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());
        ApiClient.assertProblem(api.post(token, "/career-reports/jobs/" + job, "{}"), 409, 12005);
        assertThat(called).isFalse();
        assertThat(jdbc.queryForList("SELECT * FROM career_development_reports")).isEqualTo(before);
    }

    @Test
    void 补生成匹配期间手工保存_报告仍按操作开始时的版本拒绝写入() throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        long report = ApiClient.dataId(api.post(token, "/career-reports/jobs/" + job, "{}"));
        jdbc.update("DELETE FROM job_student_matches WHERE job_id=?", job);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            ModelRequest request = call.getArgument(1);
            if (request.prompt().name().startsWith("job-student-match/")) {
                entered.countDown();
                assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return call.callRealMethod();
        }).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());
        var executor = Executors.newSingleThreadExecutor();
        try {
            var stale = executor.submit(() -> api.post(token, "/career-reports/jobs/" + job, "{}"));
            assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
            ApiClient.requireOk(api.put(token, "/career-reports/" + report, manual(1)));
            var committed = jdbc.queryForMap("SELECT * FROM career_development_reports WHERE id=?", report);
            release.countDown();
            ApiClient.assertProblem(stale.get(20, TimeUnit.SECONDS), 409, 12005);
            assertThat(jdbc.queryForMap("SELECT * FROM career_development_reports WHERE id=?", report)).isEqualTo(committed);
            assertThat(ExternalAiStubConfig.modelTransactionObservations()).containsOnly(false);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void 手工修改必须携带正版本_过期版本拒绝_成功版本递增() throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        long report = ApiClient.dataId(api.post(token, "/career-reports/jobs/" + job, "{}"));
        for (String version : new String[]{"null", "0", "-1"}) {
            ApiClient.assertProblem(api.put(token, "/career-reports/" + report,
                    "{\"revision\":" + version + ",\"reportContent\":{\"careerGoals\":[\"新目标\"]}}"), 400, 1001);
        }
        ApiClient.assertProblem(api.put(token, "/career-reports/" + report, "{\"reportContent\":{\"x\":1}}"), 400, 1001);
        String edited = ApiClient.requireOk(api.put(token, "/career-reports/" + report, manual(1)));
        assertThat(JsonPath.<Number>read(edited, "$.data.revision").longValue()).isEqualTo(2L);
        ApiClient.assertProblem(api.put(token, "/career-reports/" + report, manual(1)), 409, 12005);
        ApiClient.requireOk(api.post(token, "/career-reports/" + report + "/integrity-check", "{}"));
        assertThat(jdbc.queryForObject("SELECT revision FROM career_development_reports WHERE id=?", Long.class, report)).isEqualTo(3L);
        ApiClient.assertProblem(api.put(token, "/career-reports/" + report, manual(2)), 409, 12005);
    }

    @ParameterizedTest
    @ValueSource(strings = {"generate", "polish", "integrity-check", "manual"})
    void 写入后异常结果立即回滚_正文来源与版本全部保持原值(String operation) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        long report = ApiClient.dataId(api.post(token, "/career-reports/jobs/" + job, "{}"));
        var before = jdbc.queryForMap("SELECT * FROM career_development_reports WHERE id=?", report);
        if (operation.equals("integrity-check")) {
            doAnswer(call -> { call.callRealMethod(); return 2; }).when(reportMapper).updateIntegrityIfRevision(any(), anyLong());
        } else {
            doAnswer(call -> { call.callRealMethod(); return 2; }).when(reportMapper).replaceIfRevision(any(), anyLong(), anyBoolean());
        }
        MvcResult response = operation.equals("manual") ? api.put(token, "/career-reports/" + report, manual(1))
                : invoke(token, job, report, operation);
        assertThat(response.getResponse().getStatus()).isEqualTo(500);
        assertThat(jdbc.queryForMap("SELECT * FROM career_development_reports WHERE id=?", report)).isEqualTo(before);
    }

    @Test
    void 所有写入入口拒绝外层事务() {
        var actor = new CurrentActor(users.createPair().userA().getId());
        assertThrows(IllegalTransactionStateException.class, () -> transactions.executeWithoutResult(s -> reports.generate(actor, 1L, null)));
        assertThrows(IllegalTransactionStateException.class, () -> transactions.executeWithoutResult(s -> reports.polish(actor, 1L, null)));
        assertThrows(IllegalTransactionStateException.class, () -> transactions.executeWithoutResult(s -> reports.checkIntegrity(actor, 1L)));
        assertThrows(IllegalTransactionStateException.class, () -> transactions.executeWithoutResult(s -> reports.saveManualEdit(actor, 1L, new CareerReportUpdateRequest(1L, Map.of("x", 1)))));
    }

    private MvcResult invoke(String token, long job, long report, String operation) throws Exception {
        return operation.equals("generate") ? api.post(token, "/career-reports/jobs/" + job, "{}")
                : api.post(token, "/career-reports/" + report + "/" + operation, "{}");
    }

    private String manual(long revision) {
        return "{\"revision\":" + revision + ",\"reportContent\":{\"careerGoals\":[\"手工目标\"]}}";
    }

    private long prepare(String token, long user) throws Exception {
        long job = ApiClient.dataId(api.post(token, "/jobs", """
                {"jobName":"后端工程师","companyName":"测试企业","description":"Java 开发",
                 "location":"上海","salaryType":2,"salaryMin":10000,"salaryMax":20000}
                """));
        jdbc.update("INSERT INTO student_capability_profiles(user_id,professional_skills) VALUES (?, 'Java')", user);
        return job;
    }
}
