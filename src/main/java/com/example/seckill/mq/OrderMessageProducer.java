package com.example.seckill.mq;

import com.example.seckill.config.OrderProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 订单消息生产者：等待 publisher confirm，并处理 mandatory 消息的 return 回调。
 */
@Slf4j
@Component
public class OrderMessageProducer {

    private final RabbitTemplate rabbitTemplate;
    private final OrderProperties orderProperties;
    private final ConcurrentMap<String, CompletableFuture<Boolean>> pending = new ConcurrentHashMap<>();
    private final Set<String> returnedOrderNos = ConcurrentHashMap.newKeySet();

    public OrderMessageProducer(RabbitTemplate rabbitTemplate, OrderProperties orderProperties) {
        this.rabbitTemplate = rabbitTemplate;
        this.orderProperties = orderProperties;
        this.rabbitTemplate.setConfirmCallback((correlationData, ack, cause) -> {
            if (correlationData == null) {
                return;
            }
            String orderNo = correlationData.getId();
            CompletableFuture<Boolean> future = pending.get(orderNo);
            if (future == null) {
                return;
            }
            if (!ack) {
                log.error("RabbitMQ 消息未被确认: orderNo={}, cause={}", orderNo, cause);
            }
            future.complete(ack && !returnedOrderNos.contains(orderNo));
        });
        this.rabbitTemplate.setReturnsCallback(returned -> {
            String orderNo = returned.getMessage().getMessageProperties().getMessageId();
            log.error("RabbitMQ 消息被退回（可能未绑定路由）: orderNo={}, replyCode={}, replyText={}",
                    orderNo, returned.getReplyCode(), returned.getReplyText());
            if (orderNo == null) {
                return;
            }
            returnedOrderNos.add(orderNo);
            CompletableFuture<Boolean> future = pending.get(orderNo);
            if (future != null) {
                future.complete(false);
            }
        });
    }

    /**
     * 发送订单创建消息并等待 broker 确认。
     *
     * @return true 表示消息已被 broker 确认且未被退回；false 表示发送失败/超时/被退回
     */
    public boolean send(OrderMessage message) {
        String orderNo = message.getOrderNo();
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        pending.put(orderNo, future);
        try {
            rabbitTemplate.convertAndSend(RabbitConfig.ORDER_EXCHANGE, RabbitConfig.ORDER_ROUTING_KEY, message,
                    msg -> {
                        msg.getMessageProperties().setMessageId(orderNo);
                        return msg;
                    },
                    new CorrelationData(orderNo));
            Boolean ack = future.get(orderProperties.getPublishTimeout().toMillis(), TimeUnit.MILLISECONDS);
            return Boolean.TRUE.equals(ack);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.error("等待 RabbitMQ publisher confirm 被中断: orderNo={}", orderNo);
            return false;
        } catch (TimeoutException ex) {
            log.error("等待 RabbitMQ publisher confirm 超时: orderNo={}", orderNo);
            return false;
        } catch (ExecutionException | RuntimeException ex) {
            log.error("发送 RabbitMQ 消息失败: orderNo={}, message={}", orderNo, ex.getMessage());
            return false;
        } finally {
            pending.remove(orderNo);
            returnedOrderNos.remove(orderNo);
        }
    }
}
