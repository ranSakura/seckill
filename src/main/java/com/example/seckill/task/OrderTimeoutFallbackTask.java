package com.example.seckill.task;

import com.example.seckill.config.OrderProperties;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.service.OrderCloseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 超时关单兜底扫描：防止延迟消息发送失败或丢失导致订单永远待支付。
 *
 * <p>扫描 expire_at 早于“当前时间 - grace”的待支付订单，调用与延迟消费者相同的
 * OrderCloseService；CAS 关单保证延迟消息与兜底任务同时处理时只有一次生效。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderTimeoutFallbackTask {

    private final OrderMapper orderMapper;
    private final OrderCloseService orderCloseService;
    private final OrderProperties orderProperties;

    @Scheduled(fixedDelayString = "${seckill.order.close-scan-interval-ms:15000}")
    public void scanExpiredOrders() {
        LocalDateTime deadline = LocalDateTime.now().minus(orderProperties.getCloseScanGrace());
        int batchSize = Math.max(1, orderProperties.getCloseScanBatchSize());
        List<Order> orders = orderMapper.selectExpiredPending(deadline, batchSize);
        if (orders.isEmpty()) {
            log.debug("兜底关单扫描完成，无到期订单");
            return;
        }

        int closed = 0;
        int failed = 0;
        for (Order order : orders) {
            try {
                Order result = orderCloseService.closeOrder(order.getOrderNo(), LocalDateTime.now());
                if (result != null) {
                    closed++;
                }
            } catch (RuntimeException ex) {
                failed++;
                log.error("兜底关单失败: orderNo={}", order.getOrderNo(), ex);
            }
        }
        log.info("兜底关单扫描完成: 候选数={}, 本次关闭={}, 失败={}", orders.size(), closed, failed);
    }
}
