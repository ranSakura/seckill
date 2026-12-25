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
    private final DefaultRedisScript<Long> restoreStockScript;

    public RedisLuaScripts(StringRedisTemplate redisTemplate,
                           @Qualifier("seckillScript") DefaultRedisScript<Long> seckillScript,
                           @Qualifier("rollbackScript") DefaultRedisScript<Long> rollbackScript,
                           @Qualifier("rateLimitScript") DefaultRedisScript<Long> rateLimitScript,
                           @Qualifier("restoreStockScript") DefaultRedisScript<Long> restoreStockScript) {
        this.redisTemplate = redisTemplate;
        this.seckillScript = seckillScript;
        this.rollbackScript = rollbackScript;
        this.rateLimitScript = rateLimitScript;
        this.restoreStockScript = restoreStockScript;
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
     * 执行单用户滑动窗口限流。
     *
     * @param userId       用户 ID
     * @param limit        窗口内允许的最大请求数
     * @param windowMillis 窗口长度（毫秒）
     * @param member       本次请求的唯一成员标识
     * @param ttlMillis    ZSET 过期时间（毫秒）
     * @return 1 放行；0 限流；-1 Redis 未返回结果
     */
    public long executeRateLimit(Long userId, int limit, long windowMillis, String member, long ttlMillis) {
        Long result = redisTemplate.execute(rateLimitScript,
                List.of(RedisKeys.rateLimitKey(userId)),
                String.valueOf(limit),
                String.valueOf(windowMillis),
                member,
                String.valueOf(ttlMillis));
        return result == null ? -1L : result;
    }

    /**
     * 关单后回补 Redis 库存，幂等标记复用 seckill:compensate:{orderNo}。
     * 只 INCR 库存键，不恢复 users 资格、不删除 userId→orderNo 映射。
     *
     * @return 1 本次成功回补；0 幂等标记已存在（此前已处理）；2 幂等标记已写入但库存键不存在；-1 Redis 未返回结果
     */
    public long executeRestoreStock(Long activityId, String orderNo) {
        Long result = redisTemplate.execute(restoreStockScript,
                List.of(
                        RedisKeys.stockKey(activityId),
                        RedisKeys.compensateKey(orderNo)));
        return result == null ? -1L : result;
    }
}
