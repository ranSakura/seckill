package com.example.seckill.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 抢购接口的单用户限流配置。
 */
@Data
@Component
@ConfigurationProperties(prefix = "seckill.limiter")
public class LimiterProperties {

    /** 单用户在滑动窗口内允许的最大抢购请求数。 */
    private int userPerSecond = 5;

    /** 滑动窗口长度，默认 1 秒。 */
    private Duration window = Duration.ofSeconds(1);
}
