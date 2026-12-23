package com.example.seckill.config;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Component;

/**
 * Redis 健康检查：只发送 PING，不依赖 INFO 的字段解析。
 * 这样在 Windows 上运行旧版 Redis 时，也不会因为 INFO 中的反斜杠路径导致健康检查误报 DOWN。
 * Bean 名与 Spring Boot 自动配置的 redisHealthIndicator 相同，自动配置会自动退让。
 */
@Component("redisHealthIndicator")
public class RedisPingHealthIndicator implements HealthIndicator {

    private final RedisConnectionFactory connectionFactory;

    public RedisPingHealthIndicator(RedisConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
    }

    @Override
    public Health health() {
        try (RedisConnection connection = connectionFactory.getConnection()) {
            String pong = connection.ping();
            if ("PONG".equalsIgnoreCase(pong)) {
                return Health.up().withDetail("ping", "PONG").build();
            }
            return Health.down().withDetail("ping", String.valueOf(pong)).build();
        } catch (Exception ex) {
            return Health.down(ex).build();
        }
    }
}
