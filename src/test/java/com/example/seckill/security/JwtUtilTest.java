package com.example.seckill.security;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtUtilTest {

    private static final String SECRET = "unit-test-secret-key-at-least-32-bytes-2026";

    private JwtUtil newJwtUtil(Duration expire, String issuer) {
        JwtProperties properties = new JwtProperties();
        properties.setSecret(SECRET);
        properties.setExpire(expire);
        properties.setIssuer(issuer);
        return new JwtUtil(properties);
    }

    @Test
    void generateAndParseToken() {
        JwtUtil jwtUtil = newJwtUtil(Duration.ofHours(1), "seckill-test");

        String token = jwtUtil.generateToken(42L, "alice_01", "USER");

        Claims claims = jwtUtil.parseToken(token);
        assertEquals("42", claims.getSubject());
        assertEquals("alice_01", claims.get("username", String.class));
        assertEquals("USER", claims.get("role", String.class));
        assertEquals("seckill-test", claims.getIssuer());
        LoginUser loginUser = jwtUtil.toLoginUser(claims);
        assertEquals(42L, loginUser.userId());
        assertEquals("alice_01", loginUser.username());
        assertEquals("USER", loginUser.role());
        assertEquals(3600L, jwtUtil.getExpiresInSeconds());
    }

    @Test
    void rejectExpiredToken() {
        JwtUtil jwtUtil = newJwtUtil(Duration.ofSeconds(-10), "seckill-test");
        String token = jwtUtil.generateToken(1L, "alice_01", "USER");

        BizException exception = assertThrows(BizException.class, () -> jwtUtil.parseToken(token));
        assertEquals(ErrorCode.UNAUTHORIZED, exception.getErrorCode());
        assertEquals("登录已过期，请重新登录", exception.getMessage());
    }

    @Test
    void rejectIssuerMismatch() {
        JwtUtil issuerA = newJwtUtil(Duration.ofHours(1), "issuer-a");
        JwtUtil issuerB = newJwtUtil(Duration.ofHours(1), "issuer-b");
        String token = issuerA.generateToken(1L, "alice_01", "USER");

        BizException exception = assertThrows(BizException.class, () -> issuerB.parseToken(token));
        assertEquals(ErrorCode.UNAUTHORIZED, exception.getErrorCode());
        assertEquals("无效的登录凭证", exception.getMessage());
    }

    @Test
    void rejectTamperedToken() {
        JwtUtil jwtUtil = newJwtUtil(Duration.ofHours(1), "seckill-test");
        String token = jwtUtil.generateToken(1L, "alice_01", "USER");

        BizException exception = assertThrows(BizException.class, () -> jwtUtil.parseToken(token + "x"));
        assertEquals(ErrorCode.UNAUTHORIZED, exception.getErrorCode());
    }

    @Test
    void rejectTooShortSecret() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("too-short");
        IllegalStateException exception = assertThrows(IllegalStateException.class, () -> new JwtUtil(properties));
        assertTrue(exception.getMessage().contains("32"));
    }
}
