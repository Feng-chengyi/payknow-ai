package com.payknow.server.security;

import com.payknow.server.config.PayKnowProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * HS256 JWT 签发与验签，使用 jjwt 0.12.6 API。
 *
 * <p>载荷固定包含 sub / role / iat / exp / jti；密钥来自 PAYKNOW_JWT_SECRET，
 * 由 PayKnowProperties 保证至少 32 字节，绝不使用硬编码或空密钥。
 */
@Component
public class JwtTokenProvider {

    private final SecretKey signingKey;
    private final long expireSeconds;

    public JwtTokenProvider(PayKnowProperties properties) {
        properties.validateSecurityConfig();
        this.signingKey = Keys.hmacShaKeyFor(properties.getJwt().getSecret().getBytes(StandardCharsets.UTF_8));
        this.expireSeconds = properties.getJwt().getExpireSeconds();
    }

    /** 为已认证用户签发访问令牌。 */
    public String generateToken(UserPrincipal user) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(user.getUsername())
                .claim("role", user.getRole())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(expireSeconds)))
                .id(UUID.randomUUID().toString())
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    /** 验签并校验有效期，返回服务端可信身份；任何异常由调用方转为 40102。 */
    public UserPrincipal parse(String token) throws JwtException {
        Claims claims = Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
        String username = claims.getSubject();
        String role = claims.get("role", String.class);
        if (username == null || username.isBlank() || role == null || role.isBlank()) {
            throw new JwtException("JWT 缺少 sub 或 role 声明");
        }
        return new UserPrincipal(username, role);
    }

    public long getExpireSeconds() {
        return expireSeconds;
    }
}
