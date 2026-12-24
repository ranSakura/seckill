package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.OrderStatus;
import com.example.seckill.common.UserCouponStatus;
import com.example.seckill.entity.Order;
import com.example.seckill.entity.SeckillCoupon;
import com.example.seckill.entity.UserCoupon;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.mapper.UserCouponMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;

/**
 * 模拟支付：订单状态 CAS、发券与幂等。
 *
 * <p>先对订单行 SELECT ... FOR UPDATE 加锁，让同一订单的并发支付、关单串行化；
 * 支付成功在同一个数据库事务里把 t_order 改为已支付并插入 t_user_coupon。
 * t_user_coupon.order_no 唯一约束是发券幂等的最后防线。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderPaymentService {

    private final OrderMapper orderMapper;
    private final SeckillCouponMapper seckillCouponMapper;
    private final UserCouponMapper userCouponMapper;

    /**
     * 模拟支付。已支付订单重复调用幂等返回成功，不重复发券；
     * 已关闭或已过期的订单返回 6004。
     */
    @Transactional(rollbackFor = Exception.class)
    public PaymentResult payOrder(String orderNo, Long userId) {
        if (!StringUtils.hasText(orderNo)) {
            throw new BizException(ErrorCode.NOT_FOUND, "订单不存在");
        }
        if (userId == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "请先登录");
        }

        Order order = orderMapper.selectByOrderNoForUpdate(orderNo);
        if (order == null || !userId.equals(order.getUserId())) {
            throw new BizException(ErrorCode.NOT_FOUND, "订单不存在");
        }

        // 幂等：已经支付成功，直接返回当前订单，不再发券。
        if (order.getStatus() != null && order.getStatus() == OrderStatus.PAID.getCode()) {
            log.info("重复支付请求，幂等返回: orderNo={}, userId={}", orderNo, userId);
            return new PaymentResult(order, true);
        }

        LocalDateTime now = LocalDateTime.now();
        if (order.getStatus() == null
                || order.getStatus() != OrderStatus.PENDING.getCode()
                || order.getExpireAt() == null
                || !order.getExpireAt().isAfter(now)) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单已关闭或已过期，无法支付");
        }

        int updated = orderMapper.payIfPending(orderNo, userId, now);
        if (updated != 1) {
            throw new BizException(ErrorCode.ORDER_STATUS_INVALID, "订单状态已变化，无法支付");
        }

        SeckillCoupon coupon = seckillCouponMapper.selectById(order.getCouponId());
        if (coupon == null) {
            throw new IllegalStateException("发券失败，优惠券不存在: couponId=" + order.getCouponId());
        }

        UserCoupon userCoupon = UserCoupon.builder()
                .userId(userId)
                .couponId(coupon.getId())
                .orderNo(order.getOrderNo())
                .faceValue(coupon.getFaceValue())
                .status(UserCouponStatus.UNUSED.getCode())
                .receivedAt(now)
                .build();
        int inserted = userCouponMapper.insert(userCoupon);
        if (inserted != 1) {
            throw new IllegalStateException("发券失败，用户券插入失败: orderNo=" + orderNo);
        }

        order.setStatus(OrderStatus.PAID.getCode());
        order.setPaidAt(now);
        log.info("订单支付成功并发券: orderNo={}, userId={}, couponId={}, faceValue={}",
                orderNo, userId, coupon.getId(), coupon.getFaceValue());
        return new PaymentResult(order, false);
    }

    /**
     * 支付结果。alreadyPaid=true 表示这是对已支付订单的幂等重复请求，本次未再发券。
     */
    public record PaymentResult(Order order, boolean alreadyPaid) {
    }
}
