package com.zdmj.common.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 登录令牌的签发与验签。密钥来自 {@code app.jwt.secret}，过期判断使用应用时钟。
 */
@Component
public class JwtTokenService {

    /**
     * 令牌有效期：7 天，与登录 allowlist 的 TTL 一致。
     */
    private static final long EXPIRATION_MILLIS = 7L * 24 * 60 * 60 * 1000L;

    private final SecretKey signingKey;
    private final Clock clock;
    private final JwtParser parser;

    /**
     * @param secret {@code JWT_SECRET}，空白时拒绝启动
     * @param clock 签发和解析过期时间共用的应用时钟
     */
    public JwtTokenService(@Value("${app.jwt.secret}") String secret, Clock clock) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET 未配置，请在项目根目录 .env 中设置");
        }
        this.signingKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.clock = Objects.requireNonNull(clock, "应用时钟不能为空");
        this.parser = Jwts.parser()
                .verifyWith(signingKey)
                .clock(() -> Date.from(clock.instant()))
                .build();
    }

    /**
     * 签发包含用户编号和用户名的令牌。
     *
     * @param userId   用户编号
     * @param username 用户名
     * @return 已签名的令牌
     */
    public String generateToken(Long userId, String username) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("userId", userId);
        claims.put("username", username);

        Date now = Date.from(clock.instant());
        Date expiration = new Date(now.getTime() + EXPIRATION_MILLIS);

        return Jwts.builder()
                .claims(claims)
                .subject(String.valueOf(userId))
                .issuedAt(now)
                .expiration(expiration)
                .signWith(signingKey)
                .compact();
    }

    /**
     * 使用应用时钟一次验签并校验有效期，返回供认证复用的声明。
     *
     * @param token 请求中的令牌
     * @return 已验证声明；令牌无效、已过期或缺少认证所需字段时为 {@code null}
     */
    public Claims getClaimsFromToken(String token) {
        try {
            Claims claims = parser.parseSignedClaims(token).getPayload();
            Object userId = claims.get("userId");
            if (claims.getExpiration() == null
                    || !(userId instanceof Integer || userId instanceof Long)
                    || !(claims.get("username") instanceof String)) {
                return null;
            }
            return claims;
        } catch (JwtException | IllegalArgumentException e) {
            return null;
        }
    }
}
