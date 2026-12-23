package com.example.seckill.config;

import com.example.seckill.security.AdminRoleInterceptor;
import com.example.seckill.security.JwtAuthInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 注册 JWT 登录校验与管理端角色校验拦截器。
 */
@Configuration
@RequiredArgsConstructor
public class WebMvcConfig implements WebMvcConfigurer {

    private final JwtAuthInterceptor jwtAuthInterceptor;
    private final AdminRoleInterceptor adminRoleInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 1. 登录校验：所有 /api/v1 接口默认需要登录，公开接口显式放行。
        registry.addInterceptor(jwtAuthInterceptor)
                .addPathPatterns("/api/v1/**")
                .excludePathPatterns(
                        "/api/v1/auth/register",
                        "/api/v1/auth/login",
                        "/api/v1/activities",
                        "/api/v1/activities/**"
                )
                .order(1);

        // 2. 角色校验：管理端接口必须是 ADMIN；此时 UserContext 已由 JWT 拦截器写入。
        registry.addInterceptor(adminRoleInterceptor)
                .addPathPatterns("/api/v1/admin/**")
                .order(2);
    }
}
