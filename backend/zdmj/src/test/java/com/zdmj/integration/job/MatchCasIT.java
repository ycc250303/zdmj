package com.zdmj.integration.job;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.jobService.service.JobService;
import com.zdmj.matchService.dto.JobStudentMatchResponse;
import com.zdmj.matchService.entity.JobStudentMatch;
import com.zdmj.matchService.mapper.JobStudentMatchMapper;
import com.zdmj.matchService.service.JobStudentMatchService;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.resumeService.service.StudentCapabilityProfileService;
import com.zdmj.testsupport.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.exc.MismatchedInputException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** 通过真实数据库与 HTTP 验证匹配的目标版本竞争和输入复核。 */
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MatchCasIT extends IntegrationTestBase {
    @MockitoSpyBean(name = "testModelGateway") private ModelGateway modelGateway;
    @MockitoSpyBean private JobStudentMatchMapper matchMapper;
    @Autowired private JobStudentMatchService matchService;
    @Autowired private StudentCapabilityProfileService profiles;
    @Autowired private JobService jobs;
    @Autowired private TransactionTemplate transactions;
    private final ApiClient api;
    private final TestUsers users;
    private final TestJwt jwt;
    private final JdbcTemplate jdbc;

    @Autowired
    MatchCasIT(DatabaseCleaner cleaner, MockMvc mvc, TestUsers users, TestJwt jwt, JdbcTemplate jdbc) {
        super(cleaner);
        this.api = new ApiClient(mvc);
        this.users = users;
        this.jwt = jwt;
        this.jdbc = jdbc;
    }

    @Test
    void 匹配维度明细的值类型非法时拒绝读取且不修改匹配结果() throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        ApiClient.requireOk(api.post(token, "/matches/jobs/" + job, "{}"));
        jdbc.update("""
                UPDATE job_student_matches SET dimension_detail='{"basic":true}' WHERE job_id=?
                """, job);
        var before = jdbc.queryForMap("SELECT * FROM job_student_matches WHERE job_id=?", job);
        var result = api.get(token, "/matches/jobs/" + job);
        ApiClient.assertProblem(result, 500, 1008);
        assertThat(result.getResolvedException()).hasRootCauseInstanceOf(MismatchedInputException.class);
        assertThat(jdbc.queryForMap("SELECT * FROM job_student_matches WHERE job_id=?", job)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 同一版本并发分析_仅一次保存成功_旧请求返回冲突(boolean existing) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        if (existing) ApiClient.requireOk(api.post(token, "/matches/jobs/" + job, "{}"));
        var before = jdbc.queryForList("SELECT * FROM job_student_matches");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        doAnswer(call -> {
            if (call.getArgument(2) == JobStudentMatchResponse.class && first.compareAndSet(true, false)) {
                entered.countDown();
                assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return call.callRealMethod();
        }).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());
        var executor = Executors.newSingleThreadExecutor();
        try {
            var stale = executor.submit(() -> api.post(token, "/matches/jobs/" + job, "{}"));
            assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
            ApiClient.requireOk(api.post(token, "/matches/jobs/" + job, "{}"));
            var committed = jdbc.queryForList("SELECT * FROM job_student_matches");
            release.countDown();
            ApiClient.assertProblem(stale.get(20, TimeUnit.SECONDS), 409, 11003);
            assertThat(jdbc.queryForList("SELECT * FROM job_student_matches")).isEqualTo(committed);
            assertThat(committed).hasSize(1);
            assertThat(committed.getFirst().get("revision")).isEqualTo(existing ? 2L : 1L);
            assertThat(committed.getFirst().get("student_capability_profile_id"))
                    .isEqualTo(jdbc.queryForObject("SELECT id FROM student_capability_profiles WHERE user_id=?", Long.class, owner.getId()));
            assertThat((String) committed.getFirst().get("input_fingerprint")).matches("[0-9a-f]{64}");
            if (existing) {
                assertThat(committed.getFirst().get("id")).isEqualTo(before.getFirst().get("id"));
                assertThat(committed.getFirst().get("created_at")).isEqualTo(before.getFirst().get("created_at"));
            }
            assertThat(ExternalAiStubConfig.modelTransactionObservations()).containsOnly(false);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"profile", "job", "company", "deletedJob", "deletedProfile"})
    void 模型期间输入变化_拒绝写入且保持旧匹配(String changed) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        ApiClient.requireOk(api.post(token, "/matches/jobs/" + job, "{}"));
        var before = jdbc.queryForList("SELECT * FROM job_student_matches");
        doAnswer(call -> {
            if (call.getArgument(2) == JobStudentMatchResponse.class) {
                switch (changed) {
                    case "profile" -> jdbc.update("UPDATE student_capability_profiles SET revision=revision+1, professional_skills='新技能' WHERE user_id=?", owner.getId());
                    case "job" -> jdbc.update("UPDATE jobs SET description='新岗位内容' WHERE id=?", job);
                    case "company" -> jdbc.update("UPDATE companies SET size=999 WHERE id=(SELECT company_id FROM jobs WHERE id=?)", job);
                    case "deletedJob" -> jdbc.update("DELETE FROM jobs WHERE id=?", job);
                    case "deletedProfile" -> jdbc.update("DELETE FROM student_capability_profiles WHERE user_id=?", owner.getId());
                    default -> throw new IllegalArgumentException(changed);
                }
            }
            return call.callRealMethod();
        }).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());
        ApiClient.assertProblem(api.post(token, "/matches/jobs/" + job, "{}"), 409, 11003);
        assertThat(jdbc.queryForList("SELECT * FROM job_student_matches")).isEqualTo(before);
    }

    @Test
    void 画像编号迁移_保留历史未知来源() throws Exception {
        var postgres = TestContainers.POSTGRES;
        var migration = Files.readString(Path.of(System.getProperty("zdmj.repo.root"))
                .resolve("sql/migrations/20261129_add_match_student_profile_id.sql"));
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("CREATE TEMP TABLE job_student_matches (id BIGINT, summary TEXT)");
            statement.execute("INSERT INTO job_student_matches VALUES (1, '历史结果')");
            statement.execute(migration);
            try (var result = statement.executeQuery("SELECT student_capability_profile_id, summary FROM job_student_matches")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getObject(1)).isNull();
                assertThat(result.getString(2)).isEqualTo("历史结果");
            }
            statement.execute("INSERT INTO job_student_matches VALUES (2, '新结果', 3)");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 实际写入后检查失败_事务回滚记录与版本(boolean existing) throws Exception {
        var owner = users.createPair().userA();
        String token = jwt.authorize(owner);
        long job = prepare(token, owner.getId());
        if (existing) ApiClient.requireOk(api.post(token, "/matches/jobs/" + job, "{}"));
        var before = jdbc.queryForList("SELECT * FROM job_student_matches");
        if (existing) {
            doAnswer(call -> { call.callRealMethod(); return 2; }).when(matchMapper)
                    .replaceIfRevision(any(), ArgumentMatchers.anyLong());
        } else {
            doAnswer(call -> {
                call.callRealMethod();
                call.<JobStudentMatch>getArgument(0).setId(null);
                return 1;
            }).when(matchMapper).insertIfAbsent(any());
        }
        assertThat(api.post(token, "/matches/jobs/" + job, "{}").getResponse().getStatus()).isEqualTo(500);
        assertThat(jdbc.queryForList("SELECT * FROM job_student_matches")).isEqualTo(before);
    }

    @Test
    void 生成禁止外层事务_公开锁接口要求事务() {
        var actor = new CurrentActor(users.createPair().userA().getId());
        Assertions.assertThrows(IllegalTransactionStateException.class,
                () -> transactions.executeWithoutResult(status -> matchService.generate(actor, 1L, null)));
        Assertions.assertThrows(IllegalTransactionStateException.class,
                () -> profiles.lockCurrentProfile(actor));
        Assertions.assertThrows(IllegalTransactionStateException.class,
                () -> jobs.lockAnalysisInput(1L));
    }

    private long prepare(String token, long userId) throws Exception {
        long job = ApiClient.dataId(api.post(token, "/jobs", """
                {"jobName":"后端工程师","companyName":"测试企业","description":"Java 开发",
                 "location":"上海","salaryType":2,"salaryMin":10000,"salaryMax":20000}
                """));
        jdbc.update("INSERT INTO student_capability_profiles (user_id,professional_skills) VALUES (?, 'Java')", userId);
        return job;
    }
}
