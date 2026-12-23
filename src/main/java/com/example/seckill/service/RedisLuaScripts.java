package com.example.seckill.service;

import com.example.seckill.util.RedisKeys;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Lua 脚本执行封装：集中维护 Key 顺序与参数顺序，避免业务代码直接拼 Redis Key。
 */
@Component
public class RedisLuaScripts {

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> seckillScript;
    private final DefaultRedisScript<Long> rollbackScript;
    private final DefaultRedisScript<Long> rateLimitScript;

    public RedisLuaScripts(StringRedisTemplate redisTemplate,
                           @Qualifier("seckillScript") DefaultRedisScript<Long> seckillScript,
                           @Qualifier("rollbackScript") DefaultRedisScript<Long> rollbackScript,
                           @Qualifier("rateLimitScript") DefaultRedisScript<Long> rateLimitScript) {
        this.redisTemplate = redisTemplate;
        this.seckillScript = seckillScript;
        this.rollbackScript = rollbackScript;
        this.rateLimitScript = rateLimitScript;
    }

    /**
     * 执行秒杀预扣。
     *
     * @return 0 成功；1 售罄；2 已购；3 库存未预热；-1 Redis 未返回结果
     */
    public long executeSeckill(Long activityId, Long userId, String orderNo, long ttlSeconds) {
        Long result = redisTemplate.execute(seckillScript,
                List.of(
                        RedisKeys.stockKey(activityId),
                        RedisKeys.usersKey(activityId),
                        RedisKeys.orderKey(activityId, userId)),
                String.valueOf(userId),
                orderNo,
                String.valueOf(ttlSeconds));
        return result == null ? -1L : result;
    }

    /**
     * 执行预扣补偿。
     *
     * @return 1 本次补偿生效；0 已补偿/映射不匹配；-1 Redis 未返回结果
     */
    public long executeRollback(Long activityId, Long userId, String orderNo) {
        Long result = redisTemplate.execute(rollbackScript,
                List.of(
                        RedisKeys.stockKey(activityId),
                        RedisKeys.usersKey(activityId),
                        RedisKeys.orderKey(activityId, userId),
                        RedisKeys.compensateKey(orderNo),
                        RedisKeys.queuedOrderKey(orderNo)),
                String.valueOf(userId),
                orderNo);
        return result == null ? -1L : result;
    }

    /**
     * 执行单用户限流。
     *
     * @return 1 放行；0 限流；-1 Redis 未返回结果
     */
    public long executeRateLimit(Long userId, long windowEpochSecond, int limit, long ttlSeconds) {
        Long result = redisTemplate.execute(rateLimitScript,
                List.of(RedisKeys.rateLimitKey(userId, windowEpochSecond)),
                String.valueOf(limit),
                String.valueOf(ttlSeconds));
        return result == null ? -1L : result;
    }
}
