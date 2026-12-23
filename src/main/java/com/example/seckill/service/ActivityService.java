package com.example.seckill.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.seckill.common.ActivityStatus;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.common.PageResult;
import com.example.seckill.config.CacheProperties;
import com.example.seckill.entity.Activity;
import com.example.seckill.entity.SeckillCoupon;
import com.example.seckill.mapper.ActivityMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.ActivityVO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 活动查询服务：列表查库，详情使用 Cache Aside + 空值缓存 + 随机 TTL。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityService {

    private static final int MAX_PAGE_SIZE = 50;

    private final ActivityMapper activityMapper;
    private final SeckillCouponMapper couponMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final CacheProperties cacheProperties;
    private final ActivityAssembler assembler;

    public PageResult<ActivityVO> listActivities(int page, int size) {
        validatePage(page, size);

        LambdaQueryWrapper<Activity> wrapper = Wrappers.<Activity>lambdaQuery()
                .ne(Activity::getStatus, ActivityStatus.DRAFT.getCode())
                .orderByDesc(Activity::getStartTime)
                .orderByDesc(Activity::getId);
        Page<Activity> pageResult = activityMapper.selectPage(new Page<>(page, size), wrapper);

        List<Activity> records = pageResult.getRecords();
        Map<Long, SeckillCoupon> couponMap = loadCoupons(
                records.stream().map(Activity::getId).toList());
        List<ActivityVO> vos = records.stream()
                .map(activity -> assembler.toVO(activity, couponMap.get(activity.getId()), null))
                .toList();
        return PageResult.of(vos, pageResult.getTotal(), page, size);
    }

    public ActivityVO getActivityDetail(Long activityId) {
        validateActivityId(activityId);

        String cacheKey = RedisKeys.activityKey(activityId);
        String nullKey = RedisKeys.nullActivityKey(activityId);
        boolean cacheAvailable = true;
        try {
            if (Boolean.TRUE.equals(redisTemplate.hasKey(nullKey))) {
                throw new BizException(ErrorCode.NOT_FOUND, "活动不存在");
            }
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (StringUtils.hasText(cached)) {
                ActivityVO cachedVO = readCachedActivity(activityId, cached);
                if (cachedVO != null) {
                    return overrideStockFromRedis(cachedVO);
                }
            }
        } catch (BizException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            // Redis 故障时降级查库，保证活动详情可用。
            cacheAvailable = false;
            log.warn("读取活动缓存失败，降级查询数据库: activityId={}, message={}", activityId, ex.getMessage());
        }

        ActivityVO vo = loadActivityFromDb(activityId);
        if (cacheAvailable) {
            try {
                cacheActivity(vo);
            } catch (RuntimeException ex) {
                log.warn("写入活动缓存失败，不影响本次返回: activityId={}, message={}", activityId, ex.getMessage());
            }
        }
        return overrideStockFromRedis(vo);
    }

    /**
     * 删除活动详情缓存与空值缓存，供管理端发布活动后调用。
     * 这里不吞掉 Redis 异常，由调用方决定是否回滚。
     */
    public void evictActivityCache(Long activityId) {
        redisTemplate.delete(List.of(
                RedisKeys.activityKey(activityId),
                RedisKeys.nullActivityKey(activityId)));
    }

    private ActivityVO readCachedActivity(Long activityId, String cached) {
        try {
            return objectMapper.readValue(cached, ActivityVO.class);
        } catch (JsonProcessingException ex) {
            log.warn("活动详情缓存反序列化失败，删除损坏缓存: activityId={}", activityId);
            try {
                redisTemplate.delete(RedisKeys.activityKey(activityId));
            } catch (RuntimeException deleteEx) {
                log.warn("删除损坏缓存失败: activityId={}, message={}", activityId, deleteEx.getMessage());
            }
            return null;
        }
    }

    private ActivityVO loadActivityFromDb(Long activityId) {
        Activity activity = activityMapper.selectById(activityId);
        if (activity == null || Objects.equals(activity.getStatus(), ActivityStatus.DRAFT.getCode())) {
            cacheNullValue(activityId);
            throw new BizException(ErrorCode.NOT_FOUND, "活动不存在");
        }

        SeckillCoupon coupon = couponMapper.selectOne(
                Wrappers.<SeckillCoupon>lambdaQuery().eq(SeckillCoupon::getActivityId, activityId));
        if (coupon == null) {
            log.error("数据异常：活动没有关联优惠券 activityId={}", activityId);
            throw new BizException(ErrorCode.NOT_FOUND, "活动优惠券不存在");
        }
        return assembler.toVO(activity, coupon, null);
    }

    private void cacheActivity(ActivityVO vo) {
        long ttlSeconds = Math.max(cacheProperties.getActivityTtl().toSeconds(), 1);
        if (cacheProperties.getJitterSeconds() > 0) {
            ttlSeconds += ThreadLocalRandom.current().nextInt(cacheProperties.getJitterSeconds() + 1);
        }
        try {
            String json = objectMapper.writeValueAsString(vo);
            redisTemplate.opsForValue().set(RedisKeys.activityKey(vo.getId()), json, Duration.ofSeconds(ttlSeconds));
        } catch (JsonProcessingException ex) {
            // 序列化失败时只记录日志；缓存是可选路径，不能影响正常查询。
            log.warn("序列化活动详情缓存失败: activityId={}", vo.getId());
        }
    }

    private void cacheNullValue(Long activityId) {
        try {
            redisTemplate.opsForValue().set(RedisKeys.nullActivityKey(activityId), "1",
                    cacheProperties.getActivityNullTtl());
        } catch (RuntimeException ex) {
            log.warn("写入活动空值缓存失败: activityId={}, message={}", activityId, ex.getMessage());
        }
    }

    /**
     * Redis 中的 seckill:stock:{id} 是已发布活动的实时库存，优先覆盖缓存/数据库快照。
     */
    private ActivityVO overrideStockFromRedis(ActivityVO vo) {
        try {
            String stock = redisTemplate.opsForValue().get(RedisKeys.stockKey(vo.getId()));
            if (StringUtils.hasText(stock)) {
                vo.setAvailableStock(Integer.valueOf(stock.trim()));
            }
        } catch (NumberFormatException ex) {
            log.warn("Redis 库存值格式非法: activityId={}", vo.getId());
        } catch (RuntimeException ex) {
            // Redis 不可用时展示数据库/缓存快照，Day 1 阶段可接受；Day 2 起抢购链路会独立处理不可用场景。
            log.debug("读取 Redis 实时库存失败，使用数据库快照: activityId={}, message={}", vo.getId(), ex.getMessage());
        }
        return vo;
    }

    private Map<Long, SeckillCoupon> loadCoupons(List<Long> activityIds) {
        if (activityIds.isEmpty()) {
            return Collections.emptyMap();
        }
        return couponMapper.selectList(
                        Wrappers.<SeckillCoupon>lambdaQuery().in(SeckillCoupon::getActivityId, activityIds))
                .stream()
                .collect(Collectors.toMap(SeckillCoupon::getActivityId, Function.identity()));
    }

    private void validatePage(int page, int size) {
        if (page < 1) {
            throw new BizException(ErrorCode.PARAM_ERROR, "页码必须大于 0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new BizException(ErrorCode.PARAM_ERROR, "每页条数需在 1-" + MAX_PAGE_SIZE + " 之间");
        }
    }

    private void validateActivityId(Long activityId) {
        if (activityId == null || activityId <= 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "活动ID不合法");
        }
    }
}
