package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.OrderProperties;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.mq.OrderCreatedEvent;
import com.example.seckill.mq.OrderMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 订单落库服务：在同一个数据库事务中完成 CAS 扣库存与插入订单。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderCreationService {

    private final OrderMapper orderMapper;
    private final SeckillCouponMapper seckillCouponMapper;
    private final OrderProperties orderProperties;
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 幂等创建订单。按 orderNo 命中已存在订单时直接返回，供重复投递的消费消息复用。
     *
     * @throws BizException 数据库库存不足
     * @throws org.springframework.dao.DuplicateKeyException 并发下唯一约束冲突，由消费者判定是否幂等
     */
    @Transactional(rollbackFor = Exception.class)
    public void createOrder(OrderMessage message) {
        Order existing = orderMapper.selectByOrderNo(message.getOrderNo());
        if (existing != null) {
            log.info("订单消息幂等命中，跳过创建: orderNo={}", message.getOrderNo());
            return;
        }

        int affected = seckillCouponMapper.decreaseStock(message.getCouponId(), message.getActivityId());
        if (affected == 0) {
            throw new BizException(ErrorCode.STOCK_EMPTY, "数据库库存不足，订单创建失败");
        }

        Order order = new Order();
        order.setOrderNo(message.getOrderNo());
        order.setUserId(message.getUserId());
        order.setActivityId(message.getActivityId());
        order.setCouponId(message.getCouponId());
        order.setAmount(message.getAmount());
        order.setStatus(0);
        order.setExpireAt(LocalDateTime.now().plus(orderProperties.getPayTimeout()));
        int inserted = orderMapper.insert(order);
        if (inserted != 1) {
            throw new IllegalStateException("插入订单失败: orderNo=" + message.getOrderNo());
        }
        // 事务提交后由 OrderCloseAfterCommitListener 发送延迟关单消息；
        // 发送失败不影响订单创建，兜底扫描任务会补齐关单。
        eventPublisher.publishEvent(new OrderCreatedEvent(message.getOrderNo(), order.getExpireAt()));
        log.info("订单创建成功: orderNo={}, userId={}, activityId={}",
                message.getOrderNo(), message.getUserId(), message.getActivityId());
    }
}
