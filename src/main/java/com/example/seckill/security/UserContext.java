package com.example.seckill.security;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;

/**
 * 当前请求登录用户上下文（基于 ThreadLocal）。
 *
 * <p>必须在请求结束时清理，避免线程复用导致登录态串号。</p>
 */
public final class UserContext {

    private static final ThreadLocal<LoginUser> HOLDER = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(LoginUser loginUser) {
        HOLDER.set(loginUser);
    }

    public static LoginUser get() {
        return HOLDER.get();
    }

    public static LoginUser require() {
        LoginUser loginUser = HOLDER.get();
        if (loginUser == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "请先登录");
        }
        return loginUser;
    }

    public static void clear() {
        HOLDER.remove();
    }
}
