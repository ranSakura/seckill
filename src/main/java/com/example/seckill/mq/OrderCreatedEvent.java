package com.example.seckill.mq;

import java.time.LocalDateTime;

/**
 * 订单创建成功的进程内事务事件，由 afterCommit 监听器发送延迟关单消息。
 */
public record OrderCreatedEvent(String orderNo, LocalDateTime expireAt) {
}
