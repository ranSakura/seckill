package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.LimiterProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * 单用户固定窗口限流：每个自然秒最多 5 次抢购请求。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillRateLimiter {

    private static final long WINDOW_TTL_SECONDS = 2L;

    private final RedisLuaScripts redisLuaScripts;
    private final LimiterProperties limiterProperties;

    /**
     * @return true 放行；false 触发限流
     * @throws BizException Redis 不可用时抛出 SYSTEM_ERROR（不放行，避免绕过限流）
     */
    public boolean tryAcquire(Long userId) {
        long window = Instant.now().getEpochSecond();
        long result = redisLuaScripts.executeRateLimit(
                userId, window, limiterProperties.getUserPerSecond(), WINDOW_TTL_SECONDS);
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
