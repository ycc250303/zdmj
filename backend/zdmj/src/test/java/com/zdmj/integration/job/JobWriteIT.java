package com.zdmj.integration.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.jayway.jsonpath.JsonPath;
import com.zdmj.common.context.CurrentActor;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import com.zdmj.testsupport.TestContainers;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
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

    /** 两个请求都查无公司后再同时插入，覆盖创建和修改的同名竞争。 */
    @ParameterizedTest
    @ValueSource(strings = {"create", "update"})
    void 并发关联同名新公司_只创建一家公司且后续请求继续复用(String operation) throws Exception {
        String token = jwt.authorize(users.createPair().userA());
        Long firstJob = operation.equals("update")
                ? ApiClient.dataId(api.post(token, "/jobs", request(null, "原岗位一"))) : null;
        Long secondJob = operation.equals("update")
                ? ApiClient.dataId(api.post(token, "/jobs", request(null, "原岗位二"))) : null;
        var ready = new CountDownLatch(2);
        var inserted = new AtomicInteger();
        var reused = new AtomicInteger();
        doAnswer(call -> {
            ready.countDown();
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            int count = sessions.getMapper(CompanyMapper.class).insertIfAbsent(call.getArgument(0));
            if (count == 1) inserted.incrementAndGet();
            if (count == 0) reused.incrementAndGet();
            return count;
        }).when(companies).insertIfAbsent(any(Company.class));
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> writeCompanyJob(token, firstJob, 2));
            var second = executor.submit(() -> writeCompanyJob(token, secondJob, 7));
            String firstBody = ApiClient.requireOk(first.get(20, TimeUnit.SECONDS));
            String secondBody = ApiClient.requireOk(second.get(20, TimeUnit.SECONDS));
            Number companyId = JsonPath.read(firstBody, "$.data.companyId");
            assertThat(JsonPath.<Number>read(secondBody, "$.data.companyId").longValue())
                    .isEqualTo(companyId.longValue());
            assertThat(inserted.get()).isEqualTo(1);
            assertThat(reused.get()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM companies WHERE name='并发公司'", Integer.class))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE company_id=?", Integer.class, companyId))
                    .isEqualTo(2);
            var before = jdbc.queryForList("SELECT * FROM companies WHERE id=?", companyId);
            ApiClient.requireOk(writeCompanyJob(token, null, 3));
            assertThat(jdbc.queryForList("SELECT * FROM companies WHERE id=?", companyId)).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE company_id=?", Integer.class, companyId))
                    .isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT created_at IS NOT NULL AND updated_at IS NOT NULL FROM companies WHERE id=?",
                    Boolean.class, companyId)).isTrue();
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    /** 首个公司插入仍未提交时启动第二个请求，首个事务回滚后由第二个请求创建公司。 */
    @Test
    void 并发创建公司_先插入事务回滚_另一请求仍可成功() throws Exception {
        String token = jwt.authorize(users.createPair().userA());
        var firstCompanyCreated = new CountDownLatch(1);
        var secondCompanyAttempted = new CountDownLatch(1);
        var companyAttempts = new AtomicInteger();
        var firstJob = new AtomicBoolean(true);
        doAnswer(call -> {
            if (companyAttempts.incrementAndGet() == 2) secondCompanyAttempted.countDown();
            return sessions.getMapper(CompanyMapper.class).insertIfAbsent(call.getArgument(0));
        }).when(companies).insertIfAbsent(any(Company.class));
        doAnswer(call -> {
            if (firstJob.compareAndSet(true, false)) {
                firstCompanyCreated.countDown();
                assertThat(secondCompanyAttempted.await(20, TimeUnit.SECONDS)).isTrue();
                throw new IllegalStateException("模拟岗位写入失败并回滚公司");
            }
            return sessions.getMapper(JobMapper.class).insert((Job) call.getArgument(0));
        }).when(jobs).insert(any(Job.class));
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> writeCompanyJob(token, null, 2));
            assertThat(firstCompanyCreated.await(20, TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(() -> writeCompanyJob(token, null, 7));
            ApiClient.assertProblem(first.get(20, TimeUnit.SECONDS), 500, 1008);
            String body = ApiClient.requireOk(second.get(20, TimeUnit.SECONDS));
            Number companyId = JsonPath.read(body, "$.data.companyId");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM companies", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT size FROM companies WHERE id=?", Integer.class, companyId))
                    .isEqualTo(7);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs WHERE company_id=?", Integer.class, companyId))
                    .isEqualTo(1);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void 岗位归属_创建取当前用户_系统岗位和他人岗位不可修改或删除() throws Exception {
        var pair = users.createPair();
        String ownerToken = jwt.authorize(pair.userA());
        String otherToken = jwt.authorize(pair.userB());

        String created = ApiClient.requireOk(api.post(ownerToken, "/jobs", request(null, "归属岗位")));
        long job = JsonPath.<Number>read(created, "$.data.id").longValue();
        assertThat(JsonPath.<Number>read(created, "$.data.userId").longValue()).isEqualTo(pair.userA().getId());
        assertThat(jdbc.queryForObject("SELECT user_id FROM jobs WHERE id = ?", Long.class, job))
                .isEqualTo(pair.userA().getId());

        ApiClient.assertProblem(api.put(otherToken, "/jobs", request(job, "他人修改")), 403, 1003);
        ApiClient.assertProblem(api.delete(otherToken, "/jobs/" + job), 403, 1003);
        assertThat(jdbc.queryForObject("SELECT job_name FROM jobs WHERE id = ?", String.class, job))
                .isEqualTo("归属岗位");

        jdbc.update("UPDATE jobs SET user_id = 0 WHERE id = ?", job);
        ApiClient.assertProblem(api.put(ownerToken, "/jobs", request(job, "系统修改")), 403, 1003);
        ApiClient.assertProblem(api.delete(ownerToken, "/jobs/" + job), 403, 1003);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM jobs WHERE id = ?", Integer.class, job)).isEqualTo(1);
        ApiClient.requireOk(api.get(otherToken, "/jobs/" + job));

        jdbc.update("UPDATE jobs SET user_id = ? WHERE id = ?", pair.userA().getId(), job);
        String updated = ApiClient.requireOk(api.put(ownerToken, "/jobs", request(job, "本人修改")));
        assertThat(JsonPath.<Number>read(updated, "$.data.userId").longValue()).isEqualTo(pair.userA().getId());
        assertThat(jdbc.queryForObject("SELECT user_id FROM jobs WHERE id = ?", Long.class, job))
                .isEqualTo(pair.userA().getId());
        ApiClient.requireOk(api.delete(ownerToken, "/jobs/" + job));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM jobs WHERE id = ?", Integer.class, job)).isZero();
    }

    @Test
    void 岗位归属迁移_已有岗位归零_新岗位必须显式写入归属() throws Exception {
        var postgres = TestContainers.POSTGRES;
        String migration = Files.readString(Path.of(System.getProperty("zdmj.repo.root"))
                .resolve("sql/migrations/20261230_add_jobs_user_id.sql"));
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("SET search_path TO pg_temp");
            statement.execute("CREATE TEMP TABLE jobs (id BIGINT, updated_at TIMESTAMP)");
            statement.execute("INSERT INTO jobs VALUES (1, now()), (2, now())");
            for (String sql : migration.split(";")) {
                String statementText = sql.replaceAll("(?m)^\\s*--.*\\R?", "").trim();
                if (!statementText.isEmpty()) statement.execute(statementText);
            }
            try (var result = statement.executeQuery("SELECT user_id FROM jobs ORDER BY id")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getLong(1)).isZero();
                assertThat(result.next()).isTrue();
                assertThat(result.getLong(1)).isZero();
            }
            SQLException missingOwner = assertThrows(SQLException.class,
                    () -> statement.execute("INSERT INTO jobs (id, updated_at) VALUES (3, now())"));
            assertThat(missingOwner.getSQLState()).isEqualTo("23502");
            statement.execute("INSERT INTO jobs (id, user_id, updated_at) VALUES (3, 0, now())");
            try (var result = statement.executeQuery(
                    "SELECT to_regclass('pg_temp.idx_jobs_user_id_updated_at') IS NOT NULL")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getBoolean(1)).isTrue();
            }
        }
    }

    /** 在独立临时表上验证迁移成功和重复数据拒绝，不修改测试公共表结构。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 公司名称唯一迁移_合法数据成功_同名数据立即失败(boolean duplicate) throws Exception {
        var postgres = TestContainers.POSTGRES;
        String migration = Files.readString(Path.of(System.getProperty("zdmj.repo.root"))
                .resolve("sql/migrations/20261130_unique_company_name.sql"));
        try (var connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("SET search_path TO pg_temp");
            statement.execute("CREATE TEMP TABLE companies (id BIGINT, name VARCHAR(255) NOT NULL)");
            statement.execute("CREATE INDEX idx_companies_name ON companies(name)");
            statement.execute("INSERT INTO companies VALUES (1, '公司甲'), (2, '" + (duplicate ? "公司甲" : "公司乙") + "')");
            if (duplicate) {
                SQLException error = assertThrows(SQLException.class, () -> statement.execute(migration));
                assertThat(error.getSQLState()).isEqualTo("23505");
                statement.execute("ROLLBACK");
            } else {
                statement.execute(migration);
                SQLException error = assertThrows(SQLException.class,
                        () -> statement.execute("INSERT INTO companies VALUES (3, '公司甲')"));
                assertThat(error.getSQLState()).isEqualTo("23505");
            }
            try (var result = statement.executeQuery("SELECT count(*) FROM companies")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getInt(1)).isEqualTo(2);
            }
            try (var result = statement.executeQuery("SELECT to_regclass('idx_companies_name') IS NULL")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getBoolean(1)).isEqualTo(!duplicate);
            }
        }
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
                Job entity = call.getArgument(0);
                Wrapper<Job> wrapper = call.getArgument(1);
                sessions.getMapper(JobMapper.class).update(entity, wrapper);
                return count;
            }).when(jobs).update(any(Job.class), any());
        } else {
            doAnswer(call -> {
                Wrapper<Job> wrapper = call.getArgument(0);
                sessions.getMapper(JobMapper.class).delete(wrapper);
                return count;
            }).when(jobs).delete(any());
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
                sessions.getMapper(CompanyMapper.class).insertIfAbsent(row);
                if (!invalidCount) row.setId(null);
                return invalidCount ? 2 : 1;
            }).when(companies).insertIfAbsent(any(Company.class));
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
        CurrentActor actor = new CurrentActor(1L);
        assertThrows(IllegalTransactionStateException.class, () -> transactions.executeWithoutResult(status -> {
            switch (operation) {
                case "create" -> service.create(actor, null);
                case "update" -> service.update(actor, null);
                case "delete" -> service.delete(actor, 1L);
                case "detail" -> service.getDetail(1L);
                default -> throw new IllegalArgumentException(operation);
            }
        }));
    }

    /** 通过实际岗位接口写入同名公司及不同规模，验证复用时不会覆盖已有资料。 */
    private MvcResult writeCompanyJob(String token, Long id, int size) throws Exception {
        String body = request(id, "并发岗位").replace("岗位测试公司", "并发公司")
                .replace("\"description\":", "\"companySize\":" + size
                        + ",\"companyIndustries\":[\"软件\"],\"description\":");
        return id == null ? api.post(token, "/jobs", body) : api.put(token, "/jobs", body);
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
