package com.example.seckill.service;

import com.example.seckill.common.ActivityStatus;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.mq.OrderMessage;
import com.example.seckill.mq.OrderMessageProducer;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.ActivityVO;
import com.example.seckill.vo.SeckillResultVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 秒杀主流程：限流 → 活动校验 → Redis+Lua 预扣 → 写 queued 快照 → 发送 MQ。
 *
 * <p>MySQL 库存与订单落库由 RabbitMQ 消费者异步完成；接口返回 QUEUED 仅表示请求已被受理。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillService {

    private static final long MIN_MAPPING_TTL_SECONDS = 60L;
    private static final long EXTRA_MAPPING_TTL_SECONDS = Duration.ofDays(1).toSeconds();
    private static final Duration QUEUED_SNAPSHOT_TTL = Duration.ofHours(24);

    private final ActivityService activityService;
    private final SeckillRateLimiter seckillRateLimiter;
    private final RedisLuaScripts redisLuaScripts;
    private final OrderNoGenerator orderNoGenerator;
    private final StringRedisTemplate redisTemplate;
    private final OrderMessageProducer orderMessageProducer;

    public SeckillOutcome seckill(Long activityId, Long userId) {
        if (activityId == null || activityId <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动ID不合法");
        }
        if (userId == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED, "请先登录");
        }
        if (!seckillRateLimiter.tryAcquire(userId)) {
            throw new BizException(ErrorCode.TOO_MANY_REQUESTS);
        }

        ActivityVO activity = activityService.getActivityDetail(activityId);
        LocalDateTime now = LocalDateTime.now();
        validateActivity(activity, now);

        long ttlSeconds = Math.max(MIN_MAPPING_TTL_SECONDS,
                Duration.between(now, activity.getEndTime()).getSeconds() + EXTRA_MAPPING_TTL_SECONDS);
        String orderNo = orderNoGenerator.nextOrderNo();
        long result = redisLuaScripts.executeSeckill(activityId, userId, orderNo, ttlSeconds);

        if (result == 0L) {
            // 活动校验与 Lua 预扣之间活动可能恰好结束。此时不能继续发消息，必须先补偿 Redis 预扣。
            if (!LocalDateTime.now().isBefore(activity.getEndTime())) {
                log.warn("Lua 预扣成功但活动已结束，执行补偿: activityId={}, userId={}, orderNo={}",
                        activityId, userId, orderNo);
                compensateBestEffort(activityId, userId, orderNo);
                throw new BizException(ErrorCode.ACTIVITY_ENDED);
            }
            return enqueue(activity, userId, orderNo, now);
        }
        if (result == 2L) {
            String existingOrderNo;
            try {
                existingOrderNo = redisTemplate.opsForValue()
                        .get(RedisKeys.orderKey(activityId, userId));
            } catch (RuntimeException ex) {
                log.error("读取已有订单映射失败: activityId={}, userId={}, message={}",
                        activityId, userId, ex.getMessage());
                throw new BizException(ErrorCode.SYSTEM_ERROR, "订单状态异常，请稍后重试");
            }
            if (!StringUtils.hasText(existingOrderNo)) {
                throw new BizException(ErrorCode.SYSTEM_ERROR, "订单状态异常，请稍后重试");
            }
            return new SeckillOutcome(
                    new SeckillResultVO(existingOrderNo, "QUEUED"),
                    "您已抢购过该活动，请勿重复提交");
        }
        if (result == 1L) {
            throw new BizException(ErrorCode.STOCK_EMPTY);
        }
        if (result == 3L) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "活动库存未预热，请稍后重试");
        }
        log.error("秒杀 Lua 返回异常: activityId={}, userId={}, result={}", activityId, userId, result);
        throw new BizException(ErrorCode.SYSTEM_ERROR);
    }

    private SeckillOutcome enqueue(ActivityVO activity, Long userId, String orderNo, LocalDateTime now) {
        if (activity.getCouponId() == null || activity.getPrice() == null) {
            log.error("活动数据异常：缺少优惠券或价格 activityId={}", activity.getId());
            compensateBestEffort(activity.getId(), userId, orderNo);
            throw new BizException(ErrorCode.SYSTEM_ERROR, "活动数据异常，请稍后重试");
        }

        String queuedKey = RedisKeys.queuedOrderKey(orderNo);
        try {
            redisTemplate.opsForValue().set(queuedKey, String.valueOf(userId), QUEUED_SNAPSHOT_TTL);
        } catch (RuntimeException ex) {
            // queued 快照只影响“落库前”的订单查询，消息发送与最终落库仍可继续，因此不阻断主流程。
            log.warn("写入 queued 订单快照失败，不影响消息发送: orderNo={}, message={}",
                    orderNo, ex.getMessage());
        }

        OrderMessage message = OrderMessage.builder()
                .orderNo(orderNo)
                .userId(userId)
                .activityId(activity.getId())
                .couponId(activity.getCouponId())
                .amount(activity.getPrice())
                .createTime(now)
                .build();

        boolean sent;
        try {
            sent = orderMessageProducer.send(message);
        } catch (RuntimeException ex) {
            log.error("发送订单消息异常: orderNo={}, message={}", orderNo, ex.getMessage());
            sent = false;
        }
        if (!sent) {
            log.error("订单消息发送失败，回滚 Redis 预扣: orderNo={}, activityId={}, userId={}",
                    orderNo, activity.getId(), userId);
            compensateBestEffort(activity.getId(), userId, orderNo);
            throw new BizException(ErrorCode.SYSTEM_ERROR, "下单消息发送失败，请稍后重试");
        }
        return new SeckillOutcome(
                new SeckillResultVO(orderNo, "QUEUED"),
                "抢购成功，订单处理中");
    }

    /**
     * 回滚 Redis 预扣并清理 queued 快照。补偿异常只记日志，不覆盖对外主异常。
     */
    private void compensateBestEffort(Long activityId, Long userId, String orderNo) {
        try {
            long rollbackResult = redisLuaScripts.executeRollback(activityId, userId, orderNo);
            if (rollbackResult != 1L && rollbackResult != 0L) {
                log.error("回滚 Redis 预扣返回异常: orderNo={}, result={}", orderNo, rollbackResult);
            }
        } catch (RuntimeException ex) {
            log.error("回滚 Redis 预扣失败，需人工核对: orderNo={}, activityId={}, message={}",
                    orderNo, activityId, ex.getMessage());
        }
        try {
            redisTemplate.delete(RedisKeys.queuedOrderKey(orderNo));
        } catch (RuntimeException ex) {
            log.warn("清理 queued 快照失败: orderNo={}, message={}", orderNo, ex.getMessage());
        }
    }

    private void validateActivity(ActivityVO activity, LocalDateTime now) {
        if (activity == null || activity.getStatus() == null
                || Objects.equals(activity.getStatus(), ActivityStatus.DRAFT.getCode())) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动不存在");
        }
        if (activity.getStartTime() == null || activity.getEndTime() == null) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, "活动时间配置异常");
        }
        if (Objects.equals(activity.getStatus(), ActivityStatus.ENDED.getCode())
                || !now.isBefore(activity.getEndTime())) {
            throw new BizException(ErrorCode.ACTIVITY_ENDED);
        }
        if (!Objects.equals(activity.getStatus(), ActivityStatus.PUBLISHED.getCode())) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动不存在");
        }
        if (now.isBefore(activity.getStartTime())) {
            throw new BizException(ErrorCode.ACTIVITY_NOT_STARTED);
        }
    }

    /**
     * 抢购结果：data 返回给接口，message 用于统一响应的提示文案。
     */
    public record SeckillOutcome(SeckillResultVO data, String message) {
    }
}
