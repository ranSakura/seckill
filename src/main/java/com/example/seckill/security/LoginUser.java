package com.example.seckill.security;

/**
 * 从 JWT 解析出的当前登录用户信息，保存在请求线程的 ThreadLocal 中。
 */
public record LoginUser(Long userId, String username, String role) {
}
