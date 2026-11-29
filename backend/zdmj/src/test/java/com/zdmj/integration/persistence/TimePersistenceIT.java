package com.zdmj.integration.persistence;

import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.MutableClock;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import com.zdmj.userAuthService.entity.User;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.assertThat;

@AutoConfigureMockMvc
class TimePersistenceIT extends IntegrationTestBase {

    private final MutableClock mutableClock;
    private final TestUsers testUsers;
    private final TestJwt testJwt;
    private final ApiClient api;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    TimePersistenceIT(DatabaseCleaner databaseCleaner, MutableClock mutableClock,
            TestUsers testUsers, TestJwt testJwt, MockMvc mockMvc, JdbcTemplate jdbcTemplate) {
        super(databaseCleaner);
        this.mutableClock = mutableClock;
        this.testUsers = testUsers;
        this.testJwt = testJwt;
        this.api = new ApiClient(mockMvc);
        this.jdbcTemplate = jdbcTemplate;
    }

    @Test
    void 用户时间_固定时钟写入后再更新_创建时间不变且更新时间前进() throws Exception {
        Instant issued = Instant.parse("2024-09-01T16:30:00Z");
        mutableClock.setInstant(issued);
        User user = testUsers.createPair().userA();
        LocalDateTime created = LocalDateTime.ofInstant(issued, ZoneId.of("Asia/Shanghai"));
        assertThat(read(user.getId(), "created_at")).isEqualTo(created);
        assertThat(read(user.getId(), "updated_at")).isEqualTo(created);

        Instant updated = issued.plus(2, ChronoUnit.MINUTES);
        mutableClock.setInstant(updated);
        ApiClient.requireOk(api.put(testJwt.authorize(user), "/users/me", "{\"name\":\"新姓名\"}"));
        assertThat(read(user.getId(), "created_at")).isEqualTo(created);
        assertThat(read(user.getId(), "updated_at"))
                .isEqualTo(LocalDateTime.ofInstant(updated, ZoneId.of("Asia/Shanghai")));
    }

    @Test
    void 固定历史时间签发令牌_真实鉴权在到期瞬间有效且超过一毫秒拒绝() throws Exception {
        Instant issued = Instant.parse("2024-09-01T00:30:00Z");
        mutableClock.setInstant(issued);
        User user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        ApiClient.requireOk(api.get(token, "/users/" + user.getId()));

        Instant expiration = issued.plus(7, ChronoUnit.DAYS);
        mutableClock.setInstant(expiration.minusMillis(1));
        ApiClient.requireOk(api.get(token, "/users/" + user.getId()));
        mutableClock.setInstant(expiration);
        ApiClient.requireOk(api.get(token, "/users/" + user.getId()));
        mutableClock.setInstant(expiration.plusMillis(1));
        ApiClient.assertProblem(api.get(token, "/users/" + user.getId()), 401, 1002);
        assertThat(read(user.getId(), "updated_at"))
                .isEqualTo(LocalDateTime.ofInstant(issued, mutableClock.getZone()));
    }

    private LocalDateTime read(long userId, String column) {
        Timestamp value = jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM users WHERE id = ?", Timestamp.class, userId);
        if (value == null) {
            throw new IllegalStateException("用户时间为空: " + column);
        }
        return value.toLocalDateTime();
    }
}
