package com.example.seckill.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 缓存相关配置（seckill.cache.*）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "seckill.cache")
public class CacheProperties {

    /** 活动详情缓存基础 TTL。 */
    private Duration activityTtl = Duration.ofMinutes(10);

    /** 活动不存在时的空值缓存 TTL，用于防止缓存穿透。 */
    private Duration activityNullTtl = Duration.ofSeconds(60);

    /** 在基础 TTL 上叠加的随机秒数，用于打散缓存过期时间，防止缓存雪崩。 */
    private int jitterSeconds = 120;
}
