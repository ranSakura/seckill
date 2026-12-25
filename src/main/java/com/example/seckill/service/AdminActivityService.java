package com.example.seckill.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.seckill.common.ActivityStatus;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.dto.CreateActivityRequest;
import com.example.seckill.dto.UpdateActivityRequest;
import com.example.seckill.entity.Activity;
import com.example.seckill.entity.SeckillCoupon;
import com.example.seckill.mapper.ActivityMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.ActivityVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * 管理端活动写服务：创建（活动 + 券同事务）与发布预热（先提交数据库状态，再预热 Redis，失败则补偿回滚状态）。
 */
@Slf4j
@Service
public class AdminActivityService {

    private final ActivityMapper activityMapper;
    private final SeckillCouponMapper couponMapper;
    private final StringRedisTemplate redisTemplate;
    private final ActivityAssembler assembler;
    private final ActivityService activityService;
    private final TransactionTemplate transactionTemplate;

    public AdminActivityService(ActivityMapper activityMapper,
                                SeckillCouponMapper couponMapper,
                                StringRedisTemplate redisTemplate,
                                ActivityAssembler assembler,
                                ActivityService activityService,
                                PlatformTransactionManager transactionManager) {
        this.activityMapper = activityMapper;
        this.couponMapper = couponMapper;
        this.redisTemplate = redisTemplate;
        this.assembler = assembler;
        this.activityService = activityService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Transactional(rollbackFor = Exception.class)
    public ActivityVO createActivity(CreateActivityRequest request) {
        LocalDateTime now = LocalDateTime.now();
        if (request.getStartTime() == null || request.getEndTime() == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动开始时间和结束时间不能为空");
        }
        if (!request.getStartTime().isBefore(request.getEndTime())) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动开始时间必须早于结束时间");
        }
        if (!request.getEndTime().isAfter(now)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动结束时间必须晚于当前时间");
        }

        Activity activity = new Activity();
        activity.setTitle(request.getTitle().trim());
        activity.setDescription(trimToNull(request.getDescription()));
        activity.setStartTime(request.getStartTime());
        activity.setEndTime(request.getEndTime());
        activity.setStatus(ActivityStatus.DRAFT.getCode());
        activityMapper.insert(activity);

        SeckillCoupon coupon = new SeckillCoupon();
        coupon.setActivityId(activity.getId());
        coupon.setName(request.getCouponName().trim());
        coupon.setFaceValue(request.getFaceValue());
        coupon.setPrice(request.getPrice());
        coupon.setTotalStock(request.getTotalStock());
        coupon.setAvailableStock(request.getTotalStock());
        couponMapper.insert(coupon);

        log.info("创建活动成功: activityId={}, couponId={}, totalStock={}",
                activity.getId(), coupon.getId(), coupon.getTotalStock());
        return assembler.toVO(activity, coupon, coupon.getAvailableStock());
    }

    /**
     * 更新活动与优惠券基础信息。
     *
     * <p>数据库更新提交后删除活动详情缓存和空值缓存，下一次查询自然回源重建，避免先删缓存后更新数据库时
     * 被并发读回填旧值。已发布活动不允许修改开始/结束时间；更新接口不修改库存。</p>
     */
    public ActivityVO updateActivity(Long activityId, UpdateActivityRequest request) {
        if (activityId == null || activityId <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动ID不合法");
        }
        Activity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动不存在");
        }
        SeckillCoupon coupon = couponMapper.selectOne(
                Wrappers.<SeckillCoupon>lambdaQuery().eq(SeckillCoupon::getActivityId, activityId));
        if (coupon == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动优惠券不存在");
        }
        if (request.getStartTime() == null || request.getEndTime() == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动开始时间和结束时间不能为空");
        }
        if (!request.getStartTime().isBefore(request.getEndTime())) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动开始时间必须早于结束时间");
        }

        LocalDateTime now = LocalDateTime.now();
        boolean ended = Objects.equals(activity.getStatus(), ActivityStatus.ENDED.getCode())
                || (activity.getEndTime() != null && !activity.getEndTime().isAfter(now));
        if (ended) {
            throw new BizException(ErrorCode.ACTIVITY_ENDED, "活动已结束，无法修改");
        }

        boolean published = Objects.equals(activity.getStatus(), ActivityStatus.PUBLISHED.getCode());
        boolean timeChanged = !Objects.equals(activity.getStartTime(), request.getStartTime())
                || !Objects.equals(activity.getEndTime(), request.getEndTime());
        if (published && timeChanged) {
            // 已发布活动的库存 TTL 与延迟关单链路都以结束时间为依据，运行中改时间会破坏一致性。
            throw new BizException(ErrorCode.CONFLICT, "已发布活动不能修改开始或结束时间");
        }
        if (!published && !request.getEndTime().isAfter(now)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动结束时间必须晚于当前时间");
        }

        activity.setTitle(request.getTitle().trim());
        activity.setDescription(trimToNull(request.getDescription()));
        activity.setStartTime(request.getStartTime());
        activity.setEndTime(request.getEndTime());
        activity.setUpdatedAt(now);

        coupon.setName(request.getCouponName().trim());
        coupon.setFaceValue(request.getFaceValue());
        coupon.setPrice(request.getPrice());
        coupon.setUpdatedAt(now);

        // 只写入白名单字段：绝不能把读取时拿到的 available_stock 旧值写回，
        // 否则会覆盖下单消费者并发扣减的库存；状态条件同时防止与发布操作竞争。
        // 这里使用 Mapper 中显式的 UPDATE SQL，既避免全字段更新，也让“库存不在更新列中”可由代码审计。
        transactionTemplate.executeWithoutResult(status -> {
            int activityRows = activityMapper.updateEditableFields(activity);
            if (activityRows != 1) {
                throw new BizException(ErrorCode.CONFLICT, "活动状态已变更，请刷新后重试");
            }
            int couponRows = couponMapper.updateEditableFields(coupon);
            if (couponRows != 1) {
                throw new BizException(ErrorCode.SYSTEM_ERROR, "优惠券更新失败，请稍后重试");
            }
        });

        try {
            activityService.evictActivityCache(activityId);
        } catch (RuntimeException ex) {
            log.error("活动更新后清理缓存失败: activityId={}", activityId, ex);
            throw new BizException(ErrorCode.SYSTEM_ERROR, "活动已更新，但缓存清理失败，请稍后重试");
        }
        log.info("更新活动成功: activityId={}, status={}", activityId, activity.getStatus());
        return assembler.toVO(activity, coupon, coupon.getAvailableStock());
    }

    public ActivityVO publishActivity(Long activityId) {
        if (activityId == null || activityId <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动ID不合法");
        }
        Activity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动不存在");
        }
        if (Objects.equals(activity.getStatus(), ActivityStatus.PUBLISHED.getCode())) {
            throw new BizException(ErrorCode.CONFLICT, "活动已发布，请勿重复发布");
        }
        if (Objects.equals(activity.getStatus(), ActivityStatus.ENDED.getCode())) {
            throw new BizException(ErrorCode.ACTIVITY_ENDED, "活动已结束，无法发布");
        }

        LocalDateTime now = LocalDateTime.now();
        if (!activity.getEndTime().isAfter(now)) {
            throw new BizException(ErrorCode.ACTIVITY_ENDED, "活动已结束，无法发布");
        }
        if (!activity.getStartTime().isBefore(activity.getEndTime())) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动时间配置错误");
        }

        SeckillCoupon coupon = couponMapper.selectOne(
                Wrappers.<SeckillCoupon>lambdaQuery().eq(SeckillCoupon::getActivityId, activityId));
        if (coupon == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "活动优惠券不存在");
        }
        if (coupon.getAvailableStock() == null || coupon.getAvailableStock() <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动库存配置错误");
        }

        // 第一步：CAS 提交活动状态（草稿 0 -> 已发布 1），避免并发重复发布。
        Integer updated = transactionTemplate.execute(status -> activityMapper.publish(activityId));
        if (updated == null || updated != 1) {
            throw new BizException(ErrorCode.CONFLICT, "活动状态已变更，请刷新后重试");
        }

        // 第二步：数据库已提交，预热 Redis。任一操作失败都把状态补偿回滚为草稿。
        String stockKey = RedisKeys.stockKey(activityId);
        long ttlSeconds = Math.max(Duration.between(now, activity.getEndTime()).getSeconds()
                + Duration.ofDays(1).getSeconds(), 60);
        try {
            // 先清理可能残留的详情缓存/空值缓存（例如发布前查询过该草稿产生 404 空值缓存），再写库存。
            activityService.evictActivityCache(activityId);
            redisTemplate.delete(RedisKeys.usersKey(activityId));
            redisTemplate.opsForValue().set(stockKey, String.valueOf(coupon.getAvailableStock()),
                    Duration.ofSeconds(ttlSeconds));
        } catch (RuntimeException ex) {
            log.error("活动发布后 Redis 预热失败，回滚活动状态: activityId={}", activityId, ex);
            rollbackPublish(activityId);
            throw new BizException(ErrorCode.SYSTEM_ERROR, "活动发布失败：库存预热失败，请稍后重试");
        }

        log.info("活动发布成功: activityId={}, stock={}, stockKey={}, ttlSeconds={}",
                activityId, coupon.getAvailableStock(), stockKey, ttlSeconds);
        activity.setStatus(ActivityStatus.PUBLISHED.getCode());
        return assembler.toVO(activity, coupon, coupon.getAvailableStock());
    }

    /**
     * 发布补偿：仅把仍处于已发布状态的活动改回草稿，防止覆盖其他并发操作的结果。
     */
    private void rollbackPublish(Long activityId) {
        try {
            int rows = activityMapper.revertPublish(activityId);
            if (rows == 1) {
                log.warn("活动发布补偿成功，状态已回滚为草稿: activityId={}", activityId);
            } else {
                log.error("活动发布补偿未生效，请人工检查状态: activityId={}", activityId);
            }
        } catch (Exception ex) {
            log.error("活动发布补偿异常，请人工检查状态: activityId={}", activityId, ex);
        }
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }
}
