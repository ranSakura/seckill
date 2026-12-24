package com.example.seckill.mq;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 延迟关单消息发送器（best-effort）。
 *
 * <p>注意：不要在此类中设置 RabbitTemplate 的 confirm/returns 回调，
 * 这些回调由 OrderMessageProducer 在构造时统一安装；这里只负责发送，
 * 发送失败由 OrderTimeoutFallbackTask 的兜底扫描补关单。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderCloseMessageProducer {

    private final RabbitTemplate rabbitTemplate;

    public boolean send(OrderCloseMessage message) {
        if (message == null || !StringUtils.hasText(message.getOrderNo())) {
            log.error("延迟关单消息缺少订单号，拒绝发送");
            return false;
        }
        try {
            rabbitTemplate.convertAndSend(
                    RabbitConfig.ORDER_DELAY_EXCHANGE,
                    RabbitConfig.ORDER_DELAY_ROUTING_KEY,
                    message,
                    amqpMessage -> {
                        amqpMessage.getMessageProperties().setMessageId(message.getOrderNo());
                        return amqpMessage;
                    });
            log.debug("延迟关单消息已发送: orderNo={}", message.getOrderNo());
            return true;
        } catch (RuntimeException ex) {
            log.error("延迟关单消息发送失败，将由兜底扫描补关单: orderNo={}, message={}",
                    message.getOrderNo(), ex.getMessage());
            return false;
        }
    }
}
