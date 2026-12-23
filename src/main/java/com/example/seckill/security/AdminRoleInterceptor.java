package com.example.seckill.security;

import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.Result;
import com.example.seckill.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 管理端接口的 ADMIN 角色校验。必须排在 {@link JwtAuthInterceptor} 之后。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminRoleInterceptor implements HandlerInterceptor {

    private final JsonResponseWriter responseWriter;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        LoginUser loginUser = UserContext.get();
        if (loginUser == null) {
            responseWriter.write(response, Result.fail(ErrorCode.UNAUTHORIZED, "请先登录"));
            return false;
        }
        if (!User.ROLE_ADMIN.equals(loginUser.role())) {
            log.warn("拒绝非管理员访问管理接口: userId={}, path={}", loginUser.userId(), request.getRequestURI());
            responseWriter.write(response, Result.fail(ErrorCode.FORBIDDEN, "无权限，仅管理员可访问"));
            return false;
        }
        return true;
    }
}
