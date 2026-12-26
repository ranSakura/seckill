package com.example.seckill.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.OrderStatus;
import com.example.seckill.entity.Activity;
import com.example.seckill.entity.Order;
import com.example.seckill.entity.SeckillCoupon;
import com.example.seckill.mapper.ActivityMapper;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.ActivityStatsVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 管理端库存/订单对账数据。Redis 读取失败时仅置空 Redis 相关字段，数据库统计仍可查看。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityStatsService {

    private final ActivityMapper activityMapper;
    private final SeckillCouponMapper seckillCouponMapper;
    private final OrderMapper orderMapper;
    private final StringRedisTemplate redisTemplate;

    /**
     * 对账读取使用同一个只读事务（REPEATABLE READ）建立一致性快照，
     * 避免并发建单/关单时多次 COUNT 和库存读取落在不同时间点，产生“假不一致”告警。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ActivityStatsVO getStats(Long activityId) {
        if (activityId == null || activityId <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动ID不合法");
        }
        Activity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动不存在");
        }
        SeckillCoupon coupon = seckillCouponMapper.selectOne(
                Wrappers.<SeckillCoupon>lambdaQuery().eq(SeckillCoupon::getActivityId, activityId));
        if (coupon == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动优惠券不存在");
        }

        Long redisStock = null;
        Long redisUsers = null;
        try {
            String stockValue = redisTemplate.opsForValue().get(RedisKeys.stockKey(activityId));
            if (StringUtils.hasText(stockValue)) {
                try {
                    redisStock = Long.valueOf(stockValue.trim());
                } catch (NumberFormatException ex) {
                    log.warn("Redis 库存值格式非法: activityId={}, value={}", activityId, stockValue);
                }
            }
            redisUsers = redisTemplate.opsForSet().size(RedisKeys.usersKey(activityId));
        } catch (RuntimeException ex) {
            // Redis 故障时统一置空 Redis 相关字段，不能让已读到的部分值造成“对账正常”的假象。
            redisStock = null;
            redisUsers = null;
            log.warn("读取 Redis 对账数据失败: activityId={}, message={}", activityId, ex.getMessage());
        }

        long orderCount = countOrders(activityId, null);
        long pendingCount = countOrders(activityId, OrderStatus.PENDING.getCode());
        long paidCount = countOrders(activityId, OrderStatus.PAID.getCode());
        long closedCount = countOrders(activityId, OrderStatus.CLOSED.getCode());
        Integer totalStock = coupon.getTotalStock();
        Integer dbStock = coupon.getAvailableStock();
        boolean dbStockConsistent = totalStock != null && dbStock != null
                && (long) dbStock + pendingCount + paidCount == totalStock;
        Boolean redisStockConsistent = redisStock == null || dbStock == null
                ? null
                : redisStock == dbStock.longValue();

        return ActivityStatsVO.builder()
                .totalStock(totalStock)
                .dbStock(dbStock)
                .redisStock(redisStock)
                .redisUsers(redisUsers)
                .orderCount(orderCount)
                .pendingCount(pendingCount)
                .paidCount(paidCount)
                .closedCount(closedCount)
                .dbStockConsistent(dbStockConsistent)
                .redisStockConsistent(redisStockConsistent)
                .build();
    }

    private long countOrders(Long activityId, Integer status) {
        LambdaQueryWrapper<Order> wrapper = Wrappers.<Order>lambdaQuery()
                .eq(Order::getActivityId, activityId);
        if (status != null) {
            wrapper.eq(Order::getStatus, status);
        }
        return orderMapper.selectCount(wrapper);
    }
}
