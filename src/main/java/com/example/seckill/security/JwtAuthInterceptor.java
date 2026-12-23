package com.example.seckill.security;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.Result;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 校验 Authorization: Bearer &lt;token&gt;，并把登录用户放入 {@link UserContext}。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthInterceptor implements HandlerInterceptor {

    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtUtil jwtUtil;
    private final JsonResponseWriter responseWriter;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        UserContext.clear();
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            responseWriter.write(response, Result.fail(ErrorCode.UNAUTHORIZED, "请先登录"));
            return false;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        if (!StringUtils.hasText(token)) {
            responseWriter.write(response, Result.fail(ErrorCode.UNAUTHORIZED, "请先登录"));
            return false;
        }
        try {
            Claims claims = jwtUtil.parseToken(token);
            UserContext.set(jwtUtil.toLoginUser(claims));
            return true;
        } catch (BizException ex) {
            log.debug("JWT 鉴权失败: {}", ex.getMessage());
            responseWriter.write(response, Result.fail(ex.getErrorCode(), ex.getMessage()));
            return false;
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserContext.clear();
    }
}
