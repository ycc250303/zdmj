package com.zdmj.common.security;

import io.jsonwebtoken.security.WeakKeyException;

import com.zdmj.common.config.TimeConfiguration;
import com.zdmj.testsupport.MutableClock;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenServiceTest {

    private static final String TEST_JWT_SECRET =
            "test-jwt-secret-key-for-jwt-token-generation-2024-very-long-secret-key";
    private static final Instant ISSUED = Instant.parse("2024-09-01T00:30:00Z");
    private final MutableClock clock = new MutableClock(TimeConfiguration.ZONE_ID);
    private final JwtTokenService jwtTokenService = new JwtTokenService(TEST_JWT_SECRET, clock);

    @Test
    void 固定历史时钟_签发后可立即解析且有效期为七天() {
        clock.setInstant(ISSUED);
        String token = jwtTokenService.generateToken(1001L, "alice");
        var claims = jwtTokenService.getClaimsFromToken(token);

        assertThat(token.split("\\.")).hasSize(3);
        assertThat(claims).isNotNull();
        assertThat(claims.get("userId", Long.class)).isEqualTo(1001L);
        assertThat(claims.get("username", String.class)).isEqualTo("alice");
        assertThat(claims.getSubject()).isEqualTo("1001");
        assertThat(claims.getIssuedAt().toInstant()).isEqualTo(ISSUED);
        assertThat(claims.getExpiration().toInstant()).isEqualTo(ISSUED.plus(Duration.ofDays(7)));
    }

    @ParameterizedTest
    @CsvSource({"-1, true", "0, true", "1, false"})
    void 令牌过期_应用时钟控制到期前到期瞬间和超过一毫秒(long offsetMillis, boolean valid) {
        clock.setInstant(ISSUED);
        String token = jwtTokenService.generateToken(7L, "user");
        clock.setInstant(ISSUED.plus(Duration.ofDays(7)).plusMillis(offsetMillis));

        assertThat(jwtTokenService.getClaimsFromToken(token) != null).isEqualTo(valid);
    }

    @Test
    void 独立时钟_修改一个实例不影响另一个实例() {
        clock.setInstant(ISSUED);
        var independent = new JwtTokenService(TEST_JWT_SECRET, Clock.fixed(ISSUED, TimeConfiguration.ZONE_ID));
        String token = jwtTokenService.generateToken(7L, "user");
        clock.setInstant(ISSUED.plus(Duration.ofDays(8)));

        assertThat(jwtTokenService.getClaimsFromToken(token)).isNull();
        assertThat(independent.getClaimsFromToken(token)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid.jwt.token", "", " "})
    void 非法令牌_不返回认证声明(String token) {
        assertThat(jwtTokenService.getClaimsFromToken(token)).isNull();
    }

    @Test
    void 不同密钥签发的令牌_验签失败() {
        clock.setInstant(ISSUED);
        String token = new JwtTokenService(TEST_JWT_SECRET + "other", clock).generateToken(7L, "user");
        assertThat(jwtTokenService.getClaimsFromToken(token)).isNull();
    }

    @Test
    void 缺少过期时间或身份字段类型错误_不返回认证声明() {
        clock.setInstant(ISSUED);
        var key = Keys.hmacShaKeyFor(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8));
        String noExpiration = Jwts.builder().claims(Map.of("userId", 7, "username", "user"))
                .signWith(key).compact();
        assertThat(jwtTokenService.getClaimsFromToken(noExpiration)).isNull();
        for (var fields : List.of(
                Map.of("username", "user"), Map.of("userId", 7),
                Map.of("userId", "7", "username", "user"),
                Map.of("userId", 7.5, "username", "user"), Map.of("userId", 7, "username", 123))) {
            String token = Jwts.builder().claims(fields).expiration(Date.from(ISSUED.plusSeconds(60)))
                    .signWith(key).compact();
            assertThat(jwtTokenService.getClaimsFromToken(token)).isNull();
        }
    }

    @Test
    void 密钥或应用时钟无效_构造立即失败() {
        assertThatThrownBy(() -> new JwtTokenService(" ", clock)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new JwtTokenService("short", clock))
                .isInstanceOf(WeakKeyException.class);
        assertThatThrownBy(() -> new JwtTokenService(TEST_JWT_SECRET, null)).isInstanceOf(NullPointerException.class);
    }
}
