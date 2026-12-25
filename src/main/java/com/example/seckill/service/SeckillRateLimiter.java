package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.LimiterProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 单用户滑动窗口限流：任意连续 window 内最多 userPerSecond 次抢购请求。
 *
 * <p>使用 Redis ZSET 记录窗口内请求的时间戳，并通过 Lua 原子完成
 * “清理过期成员 → 统计 → 判断 → 写入”，避免固定窗口在边界处的双倍突发。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillRateLimiter {

    private static final long TTL_BUFFER_MILLIS = 1000L;

    private final RedisLuaScripts redisLuaScripts;
    private final LimiterProperties limiterProperties;

    /**
     * @return true 放行；false 触发限流
     * @throws BizException Redis 不可用或窗口配置非法时抛出 SYSTEM_ERROR（不放行，避免绕过限流）
     */
    public boolean tryAcquire(Long userId) {
        long windowMillis = limiterProperties.getWindow().toMillis();
        if (windowMillis <= 0) {
            log.error("限流窗口配置非法: window={}", limiterProperties.getWindow());
            throw new BizException(ErrorCode.SYSTEM_ERROR, "限流服务配置异常，请稍后重试");
        }
        long result = redisLuaScripts.executeRateLimit(
                userId,
                limiterProperties.getUserPerSecond(),
                windowMillis,
                UUID.randomUUID().toString(),
                windowMillis + TTL_BUFFER_MILLIS);
        if (result == 1L) {
            return true;
        }
        if (result == 0L) {
            return false;
        }
        log.error("限流 Lua 返回异常: userId={}, result={}", userId, result);
        throw new BizException(ErrorCode.SYSTEM_ERROR, "限流服务暂不可用，请稍后重试");
    }
}
