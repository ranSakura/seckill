package com.example.seckill.service;

import com.example.seckill.common.OrderStatus;
import com.example.seckill.config.OrderProperties;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;

/**
 * 超时关单：数据库 CAS 关单与库存回补在同一事务；事务提交后回补 Redis 库存。
 *
 * <p>关单只恢复库存，不恢复购买资格（users 集合与 userId→orderNo 映射保持不变），
 * 与产品策略“超时关单回补库存，但不恢复用户购买资格”一致。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderCloseService {

    private final OrderMapper orderMapper;
    private final SeckillCouponMapper seckillCouponMapper;
    private final RedisLuaScripts redisLuaScripts;
    private final OrderProperties orderProperties;

    /**
     * 关闭一笔到期未支付订单。幂等：订单已支付/已关闭/尚未到期时返回 null。
     *
     * @return 本次关闭的订单；无需关闭时返回 null
     */
    @Transactional(rollbackFor = Exception.class)
    public Order closeOrder(String orderNo, LocalDateTime now) {
        if (!StringUtils.hasText(orderNo)) {
            log.warn("关单请求缺少订单号，忽略");
            return null;
        }
        LocalDateTime closeTime = now == null ? LocalDateTime.now() : now;

        int updated = orderMapper.closeIfUnpaid(orderNo, closeTime);
        if (updated == 0) {
            log.debug("订单无需关单（已支付/已关闭/未到期）: orderNo={}", orderNo);
            return null;
        }

        Order order = orderMapper.selectByOrderNo(orderNo);
        if (order == null) {
            throw new IllegalStateException("关单后订单不存在: orderNo=" + orderNo);
        }

        // 数据库库存 CAS 回补，失败会抛异常回滚上面的关单更新。
        int restored = seckillCouponMapper.increaseStock(order.getCouponId(), order.getActivityId());
        if (restored != 1) {
            throw new IllegalStateException("数据库库存回补失败，回滚关单: orderNo=" + orderNo);
        }

        order.setStatus(OrderStatus.CLOSED.getCode());
        order.setClosedAt(closeTime);
        log.info("订单已关闭并回补数据库库存: orderNo={}, activityId={}, couponId={}",
                orderNo, order.getActivityId(), order.getCouponId());

        final Long activityId = order.getActivityId();
        runAfterCommit(() -> restoreRedisStock(activityId, orderNo));
        return order;
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            // 单元测试直接调用（无 Spring 事务）时立即执行。
            action.run();
        }
    }

    /**
     * Redis 库存回补失败不会回滚已提交的数据库关单；按配置重试并记录 ERROR 供对账。
     */
    private void restoreRedisStock(Long activityId, String orderNo) {
        int maxAttempts = Math.max(1, orderProperties.getConsumerMaxAttempts());
        long backoffMs = orderProperties.getConsumerRetryBackoff() == null
                ? 0L : Math.max(0L, orderProperties.getConsumerRetryBackoff().toMillis());

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                long result = redisLuaScripts.executeRestoreStock(activityId, orderNo);
                if (result == 1) {
                    log.info("Redis 库存已回补: orderNo={}, activityId={}", orderNo, activityId);
                    return;
                }
                if (result == 0) {
                    log.info("Redis 库存此前已回补（幂等标记存在）: orderNo={}", orderNo);
                    return;
                }
                if (result == 2) {
                    log.error("Redis 库存键不存在，未能回补（数据库已回补，需对账）: orderNo={}, activityId={}",
                            orderNo, activityId);
                    return;
                }
                log.warn("Redis 库存回补返回异常值: result={}, orderNo={}, attempt={}/{}, activityId={}",
                        result, orderNo, attempt, maxAttempts, activityId);
            } catch (RuntimeException ex) {
                log.warn("Redis 库存回补异常: orderNo={}, attempt={}/{}, activityId={}, message={}",
                        orderNo, attempt, maxAttempts, activityId, ex.getMessage());
            }

            if (attempt < maxAttempts && backoffMs > 0) {
                try {
                    Thread.sleep(backoffMs * attempt);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    log.error("Redis 库存回补被中断，数据库已回补，需对账: orderNo={}, activityId={}",
                            orderNo, activityId);
                    return;
                }
            }
        }
        log.error("Redis 库存回补重试耗尽，数据库已回补，需人工/定时对账: orderNo={}, activityId={}",
                orderNo, activityId);
    }
}
