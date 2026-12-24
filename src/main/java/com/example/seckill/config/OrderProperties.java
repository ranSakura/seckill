package com.example.seckill.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 订单链路配置：支付截止时间、发布确认超时与消费重试策略。
 */
@Data
@Component
@ConfigurationProperties(prefix = "seckill.order")
public class OrderProperties {

    /** 待支付订单的支付截止时间。 */
    private Duration payTimeout = Duration.ofMinutes(30);

    /** 等待 RabbitMQ publisher confirm 的最大时间。 */
    private Duration publishTimeout = Duration.ofSeconds(5);

    /** 消费系统异常时的最大尝试次数（含首次）。 */
    private int consumerMaxAttempts = 3;

    /** 本地重试退避基数，第 n 次重试等待 base * n 毫秒。 */
    private Duration consumerRetryBackoff = Duration.ofMillis(200);

    /** 兜底扫描时，在订单到期后额外等待的宽限时间。 */
    private Duration closeScanGrace = Duration.ofSeconds(5);

    /** 兜底扫描单批最多处理的过期订单数。 */
    private int closeScanBatchSize = 100;
}
