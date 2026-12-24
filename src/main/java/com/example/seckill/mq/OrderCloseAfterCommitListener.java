package com.example.seckill.mq;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 订单创建事务提交后才发送延迟关单消息，避免消费者早于订单可见时关单失败。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderCloseAfterCommitListener {

    private final OrderCloseMessageProducer orderCloseMessageProducer;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderCreated(OrderCreatedEvent event) {
        boolean sent = orderCloseMessageProducer.send(OrderCloseMessage.builder()
                .orderNo(event.orderNo())
                .expireAt(event.expireAt())
                .build());
        if (!sent) {
            log.error("订单创建成功但延迟关单消息发送失败，等待兜底扫描补关单: orderNo={}", event.orderNo());
        }
    }
}
