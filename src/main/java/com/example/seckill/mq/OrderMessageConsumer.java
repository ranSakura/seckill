package com.example.seckill.mq;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.OrderProperties;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.service.OrderCreationService;
import com.example.seckill.service.RedisLuaScripts;
import com.example.seckill.util.RedisKeys;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;

/**
 * 订单消息消费者：手动 ACK；业务失败补偿 Redis 后确认；系统异常重试耗尽后进入 DLQ。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderMessageConsumer {

    private final OrderCreationService orderCreationService;
    private final OrderMapper orderMapper;
    private final RedisLuaScripts redisLuaScripts;
    private final StringRedisTemplate redisTemplate;
    private final OrderProperties orderProperties;

    @RabbitListener(queues = RabbitConfig.ORDER_QUEUE)
    public void onOrderMessage(OrderMessage message, Channel channel,
                               @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) {
        if (!isValid(message)) {
            log.error("订单消息字段不完整，直接进入死信队列: {}", message);
            nackToDlq(channel, deliveryTag);
            return;
        }

        int maxAttempts = Math.max(1, orderProperties.getConsumerMaxAttempts());
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                orderCreationService.createOrder(message);
                onSuccess(message, channel, deliveryTag);
                return;
            } catch (BizException ex) {
                log.warn("订单业务失败，回滚 Redis 预扣并确认消息: orderNo={}, code={}, message={}",
                        message.getOrderNo(), ex.getErrorCode().getCode(), ex.getMessage());
                compensateAndAck(message, channel, deliveryTag);
                return;
            } catch (DuplicateKeyException ex) {
                handleDuplicateKey(message, channel, deliveryTag, ex);
                return;
            } catch (Exception ex) {
                log.error("订单消费系统异常（第 {}/{} 次）: orderNo={}, message={}",
                        attempt, maxAttempts, message.getOrderNo(), ex.getMessage(), ex);
                if (attempt < maxAttempts) {
                    if (!sleepBackoff(attempt)) {
                        nackToDlq(channel, deliveryTag);
                        return;
                    }
                } else {
                    // 不确定数据库事务是否已完成：保留 Redis 预扣与 queued 快照，由 DLQ 重放或人工核对，
                    // 避免在异常边界重复归还库存，导致超卖。
                    log.error("订单消费重试耗尽，消息进入死信队列: orderNo={}", message.getOrderNo());
                    nackToDlq(channel, deliveryTag);
                    return;
                }
            }
        }
    }

    /**
     * 唯一键冲突：同一 orderNo 已被并发写入视为幂等成功；其他冲突按业务失败补偿。
     */
    private void handleDuplicateKey(OrderMessage message, Channel channel, long deliveryTag,
                                    DuplicateKeyException ex) {
        try {
            if (orderMapper.selectByOrderNo(message.getOrderNo()) != null) {
                log.info("订单已存在，按幂等成功处理: orderNo={}", message.getOrderNo());
                onSuccess(message, channel, deliveryTag);
                return;
            }
        } catch (RuntimeException queryEx) {
            log.error("唯一键冲突后查询订单失败，消息进入死信队列: orderNo={}, message={}",
                    message.getOrderNo(), queryEx.getMessage(), queryEx);
            nackToDlq(channel, deliveryTag);
            return;
        }
        log.warn("订单唯一键冲突且非同一订单号，按业务失败补偿: orderNo={}, message={}",
                message.getOrderNo(), ex.getMessage());
        compensateAndAck(message, channel, deliveryTag);
    }

    private void onSuccess(OrderMessage message, Channel channel, long deliveryTag) {
        // createOrder 的事务已提交，这里的成功日志不再占用数据库行锁。
        log.info("订单创建成功: orderNo={}, userId={}, activityId={}",
                message.getOrderNo(), message.getUserId(), message.getActivityId());
        deleteQueuedBestEffort(message.getOrderNo());
        ack(channel, deliveryTag);
    }

    /**
     * 业务失败（如 DB 库存不足、重复购买）：回滚 Redis 预扣后 ACK。
     * 补偿脚本/Redis 暂时不可用时本地重试；仍失败则把消息交给 DLQ 等待人工/重放。
     */
    private void compensateAndAck(OrderMessage message, Channel channel, long deliveryTag) {
        int maxAttempts = Math.max(1, orderProperties.getConsumerMaxAttempts());
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                long result = redisLuaScripts.executeRollback(
                        message.getActivityId(), message.getUserId(), message.getOrderNo());
                if (result == 0L || result == 1L) {
                    deleteQueuedBestEffort(message.getOrderNo());
                    ack(channel, deliveryTag);
                    return;
                }
                throw new IllegalStateException("Redis 回滚脚本返回异常值: " + result);
            } catch (RuntimeException ex) {
                log.error("补偿 Redis 预扣失败（第 {}/{} 次）: orderNo={}, message={}",
                        attempt, maxAttempts, message.getOrderNo(), ex.getMessage(), ex);
                if (attempt < maxAttempts) {
                    if (!sleepBackoff(attempt)) {
                        nackToDlq(channel, deliveryTag);
                        return;
                    }
                }
            }
        }
        log.error("补偿重试耗尽，消息进入死信队列: orderNo={}", message.getOrderNo());
        nackToDlq(channel, deliveryTag);
    }

    private boolean sleepBackoff(int attempt) {
        long millis = Math.max(0L, orderProperties.getConsumerRetryBackoff().toMillis()) * attempt;
        if (millis <= 0) {
            return true;
        }
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.error("订单消费重试等待被中断");
            return false;
        }
    }

    private void deleteQueuedBestEffort(String orderNo) {
        try {
            redisTemplate.delete(RedisKeys.queuedOrderKey(orderNo));
        } catch (RuntimeException ex) {
            // 数据库已有订单时查询会优先命中 DB，queued 快照清理失败不影响正确性。
            log.warn("删除 queued 订单快照失败: orderNo={}, message={}", orderNo, ex.getMessage());
        }
    }

    private void ack(Channel channel, long deliveryTag) {
        try {
            channel.basicAck(deliveryTag, false);
        } catch (IOException ex) {
            log.error("RabbitMQ basicAck 失败，消息可能重投: deliveryTag={}, message={}",
                    deliveryTag, ex.getMessage(), ex);
        }
    }

    private void nackToDlq(Channel channel, long deliveryTag) {
        try {
            channel.basicNack(deliveryTag, false, false);
        } catch (IOException ex) {
            log.error("RabbitMQ basicNack 失败，消息可能重投: deliveryTag={}, message={}",
                    deliveryTag, ex.getMessage(), ex);
        }
    }

    private boolean isValid(OrderMessage message) {
        return message != null
                && StringUtils.hasText(message.getOrderNo())
                && message.getUserId() != null
                && message.getActivityId() != null
                && message.getCouponId() != null
                && message.getAmount() != null
                && message.getCreateTime() != null;
    }
}
