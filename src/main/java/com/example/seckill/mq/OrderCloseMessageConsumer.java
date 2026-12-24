package com.example.seckill.mq;

import com.example.seckill.config.OrderProperties;
import com.example.seckill.service.OrderCloseService;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.time.LocalDateTime;

/**
 * 延迟关单消费者：手动 ACK，重试耗尽或消息非法时 NACK 到统一 DLQ。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderCloseMessageConsumer {

    private final OrderCloseService orderCloseService;
    private final OrderProperties orderProperties;

    @RabbitListener(queues = RabbitConfig.ORDER_CLOSE_QUEUE)
    public void onMessage(OrderCloseMessage message, Channel channel,
                          @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        if (message == null || !StringUtils.hasText(message.getOrderNo())) {
            log.error("无效的延迟关单消息，直接进入死信队列: {}", message);
            safeNack(channel, deliveryTag);
            return;
        }

        String orderNo = message.getOrderNo();
        int maxAttempts = Math.max(1, orderProperties.getConsumerMaxAttempts());
        long backoffMs = orderProperties.getConsumerRetryBackoff() == null
                ? 0L : Math.max(0L, orderProperties.getConsumerRetryBackoff().toMillis());

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                orderCloseService.closeOrder(orderNo, LocalDateTime.now());
                channel.basicAck(deliveryTag, false);
                return;
            } catch (RuntimeException ex) {
                log.warn("关单消息处理失败: orderNo={}, attempt={}/{}, message={}",
                        orderNo, attempt, maxAttempts, ex.getMessage());
                if (attempt >= maxAttempts) {
                    log.error("关单消息重试耗尽，进入死信队列: orderNo={}", orderNo, ex);
                    safeNack(channel, deliveryTag);
                    return;
                }
                try {
                    Thread.sleep(backoffMs * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.error("关单消息处理被中断，进入死信队列: orderNo={}", orderNo);
                    safeNack(channel, deliveryTag);
                    return;
                }
            }
        }
    }

    private void safeNack(Channel channel, long deliveryTag) {
        try {
            channel.basicNack(deliveryTag, false, false);
        } catch (IOException ex) {
            log.error("关单消息 NACK 失败: deliveryTag={}, message={}", deliveryTag, ex.getMessage());
        }
    }
}
