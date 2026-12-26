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
 * 订单落库服务：在同一个数据库事务中插入订单并 CAS 扣库存。
 *
 * <p>先插入订单、后扣库存，让同一活动的优惠券热点行锁只覆盖最少的写操作；
 * 任一步失败都由数据库事务整体回滚。</p>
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

        // 热点优惠券行锁只包住 UPDATE + 提交；插入订单在拿到行锁前完成。
        // 库存不足时抛异常，由数据库事务回滚上面已插入的订单。
        int affected = seckillCouponMapper.decreaseStock(message.getCouponId(), message.getActivityId());
        if (affected == 0) {
            throw new BizException(ErrorCode.STOCK_EMPTY, "数据库库存不足，订单创建失败");
        }

        // 事务提交后由 OrderCloseAfterCommitListener 发送延迟关单消息；
        // 发送失败不影响订单创建，兜底扫描任务会补齐关单。
        eventPublisher.publishEvent(new OrderCreatedEvent(message.getOrderNo(), order.getExpireAt()));
        // 每单成功日志放在消费者事务提交之后输出，避免日志 I/O 延长数据库行锁持有时间。
    }
}
