package com.example.seckill.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.OrderStatus;
import com.example.seckill.common.PageResult;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.OrderVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 订单查询服务：数据库为最终依据；数据库查不到时用 queued 快照返回 QUEUED。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderQueryService {

    private static final int MAX_PAGE_SIZE = 50;

    private final OrderMapper orderMapper;
    private final StringRedisTemplate redisTemplate;

    /**
     * 查询单条订单。只允许订单所有人查询，其他人统一返回“订单不存在”。
     */
    public OrderVO getOrder(String orderNo, Long userId) {
        if (!StringUtils.hasText(orderNo)) {
            throw new BizException(ErrorCode.NOT_FOUND, "订单不存在");
        }
        if (userId == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "请先登录");
        }

        Order order = orderMapper.selectByOrderNo(orderNo);
        if (order != null) {
            if (!userId.equals(order.getUserId())) {
                throw new BizException(ErrorCode.NOT_FOUND, "订单不存在");
            }
            return toVO(order);
        }

        String queuedUserId;
        try {
            queuedUserId = redisTemplate.opsForValue().get(RedisKeys.queuedOrderKey(orderNo));
        } catch (RuntimeException ex) {
            log.error("读取排队中订单失败: orderNo={}, message={}", orderNo, ex.getMessage());
            throw new BizException(ErrorCode.SYSTEM_ERROR, "订单查询服务暂不可用，请稍后重试");
        }
        if (StringUtils.hasText(queuedUserId) && queuedUserId.trim().equals(String.valueOf(userId))) {
            return queuedVO(orderNo);
        }
        throw new BizException(ErrorCode.NOT_FOUND, "订单不存在");
    }

    /**
     * 我的订单分页。只返回已落库的订单；排队中的订单可通过单条查询确认 QUEUED。
     */
    public PageResult<OrderVO> listMyOrders(Long userId, int page, int size) {
        if (userId == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "请先登录");
        }
        if (page < 1) {
            throw new BizException(ErrorCode.PARAM_ERROR, "页码必须大于 0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new BizException(ErrorCode.PARAM_ERROR, "每页条数需在 1-" + MAX_PAGE_SIZE + " 之间");
        }

        LambdaQueryWrapper<Order> wrapper = Wrappers.<Order>lambdaQuery()
                .eq(Order::getUserId, userId)
                .orderByDesc(Order::getCreatedAt)
                .orderByDesc(Order::getId);
        Page<Order> pageResult = orderMapper.selectPage(new Page<>(page, size), wrapper);
        List<OrderVO> records = pageResult.getRecords().stream().map(this::toVO).toList();
        return PageResult.of(records, pageResult.getTotal(), page, size);
    }

    private OrderVO toVO(Order order) {
        return OrderVO.builder()
                .orderNo(order.getOrderNo())
                .status(OrderStatus.nameOf(order.getStatus()))
                .statusText(OrderStatus.descOf(order.getStatus()))
                .activityId(order.getActivityId())
                .couponId(order.getCouponId())
                .amount(order.getAmount())
                .expireAt(order.getExpireAt())
                .paidAt(order.getPaidAt())
                .closedAt(order.getClosedAt())
                .createdAt(order.getCreatedAt())
                .build();
    }

    private OrderVO queuedVO(String orderNo) {
        return OrderVO.builder()
                .orderNo(orderNo)
                .status("QUEUED")
                .statusText("排队中")
                .build();
    }
}
