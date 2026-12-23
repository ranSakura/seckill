package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.util.RedisKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 订单号生成器：S + 毫秒级时间前缀 + Redis 当日自增序列（8 位）。
 *
 * <p>使用 Redis INCR 保证多个应用实例之间也不重复；序列键保留 2 天，便于排查。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderNoGenerator {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter ORDER_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final Duration SEQUENCE_TTL = Duration.ofDays(2);

    private final StringRedisTemplate redisTemplate;

    public String nextOrderNo() {
        LocalDateTime now = LocalDateTime.now();
        String key = RedisKeys.orderSeqKey(now.format(DATE_FORMATTER));
        Long sequence = redisTemplate.opsForValue().increment(key);
        if (sequence == null) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "生成订单号失败，请稍后重试");
        }
        if (sequence == 1L) {
            try {
                redisTemplate.expire(key, SEQUENCE_TTL);
            } catch (RuntimeException ex) {
                // 过期时间未设置只影响 Redis 中序列键的清理，不影响订单号唯一性。
                log.warn("设置订单号序列键过期时间失败: key={}, message={}", key, ex.getMessage());
            }
        }
        return "S" + now.format(ORDER_TIME_FORMATTER) + String.format("%08d", sequence);
    }
}
