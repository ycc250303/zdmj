package com.zdmj.integration.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;

import com.jayway.jsonpath.JsonPath;
import com.zdmj.jobService.entity.Job;
import com.zdmj.jobService.entity.Company;
import com.zdmj.jobService.mapper.CompanyMapper;
import com.zdmj.jobService.mapper.JobMapper;
import com.zdmj.jobService.service.JobService;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 使用真实 PostgreSQL、Redis 和同步屏障验证岗位写入及历史引用。 */
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class JobWriteIT extends IntegrationTestBase {
    @MockitoSpyBean private JobMapper jobs;
    @MockitoSpyBean private CompanyMapper companies;
    @MockitoSpyBean private StringRedisTemplate redis;
    @Autowired private SqlSessionTemplate sessions;
    @Autowired private JobService service;
    @Autowired private TransactionTemplate transactions;
    private final ApiClient api;
    private final TestUsers users;
    private final TestJwt jwt;
    private final JdbcTemplate jdbc;

    @Autowired
    JobWriteIT(DatabaseCleaner cleaner, MockMvc mvc, TestUsers users, TestJwt jwt, JdbcTemplate jdbc) {
        super(cleaner);
        this.api = new ApiClient(mvc);
        this.users = users;
        this.jwt = jwt;
        this.jdbc = jdbc;
    }

    @ParameterizedTest
    @ValueSource(strings = {"update", "delete"})
    void 旧查询在写入后恢复_不能把过期岗位重新写入缓存(String operation) throws Exception {
        String token = jwt.authorize(users.createPair().userA());
        long job = ApiClient.dataId(api.post(token, "/jobs", request(null, "旧岗位")));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        doAnswer(call -> {
            Object result = sessions.getMapper(JobMapper.class).selectDetailById(job);
            if (first.compareAndSet(true, false)) {
                entered.countDown();
                assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            }
            return result;
        }).when(jobs).selectDetailById(job);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var stale = executor.submit(() -> api.get(token, "/jobs/" + job));
            assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
            ApiClient.requireOk(operation.equals("update")
                    ? api.put(token, "/jobs", request(job, "新岗位"))
                    : api.delete(token, "/jobs/" + job));
            release.countDown();
            ApiClient.requireOk(stale.get(20, TimeUnit.SECONDS));
            assertThat(redis.hasKey(detailKey(job))).isFalse();
            if (operation.equals("update")) {
                String current = ApiClient.requireOk(api.get(token, "/jobs/" + job));
                assertThat(JsonPath.<String>read(current, "$.data.jobName")).isEqualTo("新岗位");
            } else {
                ApiClient.assertProblem(api.get(token, "/jobs/" + job), 404, 10001);
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void 删除岗位_保留历史匹配及报告_本人可以继续查看() throws Exception {
        var pair = users.createPair();
        String token = jwt.authorize(pair.userA());
        long job = ApiClient.dataId(api.post(token, "/jobs", request(null, "历史岗位")));
        jdbc.update("INSERT INTO job_student_matches (user_id, job_id, overall_score) VALUES (?, ?, 80)",
                pair.userA().getId(), job);
        jdbc.update("""
                INSERT INTO career_development_reports (user_id, job_id, report_content)
                VALUES (?, ?, '{"careerGoals":"继续学习"}'::jsonb)
                """, pair.userA().getId(), job);
        ApiClient.requireOk(api.get(token, "/jobs/" + job));

        ApiClient.requireOk(api.delete(token, "/jobs/" + job));

        ApiClient.assertProblem(api.get(token, "/jobs/" + job), 404, 10001);
        String matches = ApiClient.requireOk(api.get(token, "/matches"));
        assertThat(JsonPath.<Integer>read(matches, "$.data.total")).isEqualTo(1);
        assertThat(JsonPath.<Object>read(matches, "$.data.list[0].jobName")).isNull();
        ApiClient.requireOk(api.get(token, "/matches/jobs/" + job));
        ApiClient.requireOk(api.get(token, "/career-reports/jobs/" + job));
        String other = jwt.authorize(pair.userB());
        assertThat(JsonPath.<Integer>read(ApiClient.requireOk(api.get(other, "/matches")), "$.data.total"))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM job_student_matches", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM career_development_reports", Integer.class)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "update", "delete"})
    void 数据库提交完成后清除缓存_清除期间可以读取已提交结果(String operation) throws Exception {
        String token = jwt.authorize(users.createPair().userA());
        long job = operation.equals("create") ? 1 : ApiClient.dataId(api.post(token, "/jobs", request(null, "旧岗位")));
        var observed = new AtomicBoolean();
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            var names = jdbc.queryForList("SELECT job_name FROM jobs WHERE id=?", String.class, job);
            assertThat(names).containsExactly(operation.equals("delete") ? new String[0] : new String[]{"新岗位"});
            observed.set(true);
            return call.callRealMethod();
        }).when(redis).execute(any(RedisScript.class), anyList());

        ApiClient.requireOk(write(token, job, operation));

        assertThat(observed).isTrue();
        assertThat(redis.hasKey(detailKey(job))).isFalse();
        assertThat(redis.hasKey("null:value:" + detailKey(job))).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"create,0", "create,2", "update,0", "update,2", "delete,0", "delete,2"})
    void 实际写入后返回异常数量_数据库整体回滚且不清除缓存(String operation, int count) throws Exception {
        String token = jwt.authorize(users.createPair().userA());
        long job = operation.equals("create") ? 1 : ApiClient.dataId(api.post(token, "/jobs", request(null, "旧岗位")));
        if (!operation.equals("create")) ApiClient.requireOk(api.get(token, "/jobs/" + job));
        var before = jdbc.queryForList("SELECT * FROM jobs");
        var companiesBefore = jdbc.queryForList("SELECT * FROM companies");
        String cache = redis.opsForValue().get(detailKey(job));
        String version = redis.opsForValue().get("job:detail:version");
        if (operation.equals("create")) {
            doAnswer(call -> {
                sessions.getMapper(JobMapper.class).insert((Job) call.getArgument(0));
                return count;
            }).when(jobs).insert(any(Job.class));
        } else if (operation.equals("update")) {
            doAnswer(call -> {
                sessions.getMapper(JobMapper.class).updateById((Job) call.getArgument(0));
                return count;
            }).when(jobs).updateById(any(Job.class));
        } else {
            doAnswer(call -> {
                sessions.getMapper(JobMapper.class).deleteById(job);
                return count;
            }).when(jobs).deleteById(job);
        }

        var result = write(token, job, operation);

        ApiClient.assertProblem(result, !operation.equals("create") && count == 0 ? 404 : 500,
                !operation.equals("create") && count == 0 ? 10001 : 1008);
        assertThat(jdbc.queryForList("SELECT * FROM jobs")).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM companies")).isEqualTo(companiesBefore);
        assertThat(redis.opsForValue().get(detailKey(job))).isEqualTo(cache);
        assertThat(redis.opsForValue().get("job:detail:version")).isEqualTo(version);
    }

    @ParameterizedTest
    @CsvSource({"job,false", "company,false", "company,true"})
    void 新增岗位或公司未回填编号或返回异常数量_整体回滚(String target, boolean invalidCount) throws Exception {
        String token = jwt.authorize(users.createPair().userA());
        if (target.equals("job")) {
            doAnswer(call -> {
                Job row = call.getArgument(0);
                sessions.getMapper(JobMapper.class).insert(row);
                row.setId(null);
                return 1;
            }).when(jobs).insert(any(Job.class));
        } else {
            doAnswer(call -> {
                Company row = call.getArgument(0);
                sessions.getMapper(CompanyMapper.class).insert(row);
                if (!invalidCount) row.setId(null);
                return invalidCount ? 2 : 1;
            }).when(companies).insert(any(Company.class));
        }

        ApiClient.assertProblem(api.post(token, "/jobs", request(null, "新岗位")), 500, 1008);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM companies", Integer.class)).isZero();
        assertThat(redis.hasKey("job:detail:version")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "update", "delete"})
    void 提交后缓存清除失败_返回明确故障且数据库保持已提交状态(String operation) throws Exception {
        String token = jwt.authorize(users.createPair().userA());
        long job = operation.equals("create") ? 1 : ApiClient.dataId(api.post(token, "/jobs", request(null, "旧岗位")));
        if (!operation.equals("create")) ApiClient.requireOk(api.get(token, "/jobs/" + job));
        String cached = redis.opsForValue().get(detailKey(job));
        doAnswer(call -> {
            throw new RedisConnectionFailureException("岗位缓存清除故障");
        }).when(redis).execute(any(RedisScript.class), anyList());

        var result = write(token, job, operation);

        ApiClient.assertProblem(result, 503, 10002);
        assertThat(JsonPath.<String>read(result.getResponse().getContentAsString(), "$.detail"))
                .contains("数据已提交");
        var names = jdbc.queryForList("SELECT job_name FROM jobs WHERE id=?", String.class, job);
        assertThat(names).containsExactly(operation.equals("delete") ? new String[0] : new String[]{"新岗位"});
        assertThat(redis.opsForValue().get(detailKey(job))).isEqualTo(cached);
        if (cached != null) assertThat(redis.getExpire(detailKey(job))).isBetween(1L, 600L);
    }

    @Test
    void 不存在查询在创建提交后恢复_不能重新写入空值缓存() throws Exception {
        String token = jwt.authorize(users.createPair().userA());
        jdbc.execute("SELECT setval(pg_get_serial_sequence('jobs', 'id'), 10000, false)");
        long job = 10000;
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            var result = sessions.getMapper(JobMapper.class).selectDetailById(job);
            entered.countDown();
            assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            return result;
        }).when(jobs).selectDetailById(job);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var stale = executor.submit(() -> api.get(token, "/jobs/" + job));
            assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(ApiClient.dataId(api.post(token, "/jobs", request(null, "新岗位")))).isEqualTo(job);
            release.countDown();
            ApiClient.assertProblem(stale.get(20, TimeUnit.SECONDS), 404, 10001);
            assertThat(redis.hasKey("null:value:" + detailKey(job))).isFalse();
            ApiClient.requireOk(api.get(token, "/jobs/" + job));
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "update", "delete", "detail"})
    void 缓存相关入口拒绝外层事务_避免提前清除或缓存未提交内容(String operation) {
        assertThrows(IllegalTransactionStateException.class, () -> transactions.executeWithoutResult(status -> {
            switch (operation) {
                case "create" -> service.create(null);
                case "update" -> service.update(null);
                case "delete" -> service.delete(1L);
                case "detail" -> service.getDetail(1L);
                default -> throw new IllegalArgumentException(operation);
            }
        }));
    }

    private MvcResult write(String token, long job, String operation) throws Exception {
        return switch (operation) {
            case "create" -> api.post(token, "/jobs", request(null, "新岗位"));
            case "update" -> api.put(token, "/jobs", request(job, "新岗位"));
            case "delete" -> api.delete(token, "/jobs/" + job);
            default -> throw new IllegalArgumentException(operation);
        };
    }

    private static String request(Long id, String name) {
        return """
                {%s "jobName":"%s", "companyName":"岗位测试公司", "description":"负责后端开发",
                 "location":"上海", "salaryMin":10000, "salaryMax":20000, "salaryType":2}
                """.formatted(id == null ? "" : "\"id\":" + id + ",", name);
    }

    private static String detailKey(long id) {
        return "job:detail:" + id;
    }
}
