package com.example.seckill.service;

import com.example.seckill.common.ActivityStatus;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.CacheProperties;
import com.example.seckill.entity.Activity;
import com.example.seckill.entity.SeckillCoupon;
import com.example.seckill.mapper.ActivityMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.ActivityVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ActivityServiceTest {

    @Mock
    private ActivityMapper activityMapper;
    @Mock
    private SeckillCouponMapper couponMapper;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private ActivityService activityService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().findAndRegisterModules();
        activityService = new ActivityService(activityMapper, couponMapper, redisTemplate,
                objectMapper, new CacheProperties(), new ActivityAssembler());
    }

    @Test
    void cacheHitReturnsCachedDetailWithoutDatabase() throws Exception {
        ActivityVO cached = ActivityVO.builder()
                .id(1L)
                .title("缓存活动")
                .availableStock(50)
                .build();
        String json = objectMapper.writeValueAsString(cached);
        when(redisTemplate.hasKey(RedisKeys.nullActivityKey(1L))).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.activityKey(1L))).thenReturn(json);
        when(valueOperations.get(RedisKeys.stockKey(1L))).thenReturn("8");

        ActivityVO result = activityService.getActivityDetail(1L);

        assertEquals("缓存活动", result.getTitle());
        assertEquals(8, result.getAvailableStock());
        verifyNoInteractions(activityMapper, couponMapper);
    }

    @Test
    void cacheMissLoadsDatabaseAndCachesWithTtl() throws Exception {
        when(redisTemplate.hasKey(RedisKeys.nullActivityKey(1L))).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.activityKey(1L))).thenReturn(null);
        when(valueOperations.get(RedisKeys.stockKey(1L))).thenReturn("9");
        when(activityMapper.selectById(1L)).thenReturn(publishedActivity());
        when(couponMapper.selectOne(any())).thenReturn(coupon());

        ActivityVO result = activityService.getActivityDetail(1L);

        assertEquals("数据库活动", result.getTitle());
        assertEquals(9, result.getAvailableStock());
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(valueOperations).set(eq(RedisKeys.activityKey(1L)), anyString(), ttlCaptor.capture());
        long ttlSeconds = ttlCaptor.getValue().getSeconds();
        assertTrue(ttlSeconds >= 600 && ttlSeconds <= 720,
                "TTL 应为 10 分钟基础值加 0-120 秒随机抖动，实际=" + ttlSeconds);
    }

    @Test
    void nullCacheHitThrowsNotFoundWithoutDatabase() {
        when(redisTemplate.hasKey(RedisKeys.nullActivityKey(1L))).thenReturn(true);

        BizException exception = assertThrows(BizException.class,
                () -> activityService.getActivityDetail(1L));

        assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode());
        verifyNoInteractions(activityMapper, couponMapper);
    }

    @Test
    void missingActivityCachesNullValue() {
        when(redisTemplate.hasKey(RedisKeys.nullActivityKey(1L))).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.activityKey(1L))).thenReturn(null);
        when(activityMapper.selectById(1L)).thenReturn(null);

        BizException exception = assertThrows(BizException.class,
                () -> activityService.getActivityDetail(1L));

        assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode());
        verify(valueOperations).set(RedisKeys.nullActivityKey(1L), "1", Duration.ofSeconds(60));
    }

    @Test
    void malformedCacheIsDeletedAndReloaded() {
        when(redisTemplate.hasKey(RedisKeys.nullActivityKey(1L))).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.activityKey(1L))).thenReturn("not-json");
        when(valueOperations.get(RedisKeys.stockKey(1L))).thenReturn("3");
        when(activityMapper.selectById(1L)).thenReturn(publishedActivity());
        when(couponMapper.selectOne(any())).thenReturn(coupon());

        ActivityVO result = activityService.getActivityDetail(1L);

        assertEquals("数据库活动", result.getTitle());
        verify(redisTemplate).delete(RedisKeys.activityKey(1L));
        verify(valueOperations).set(eq(RedisKeys.activityKey(1L)), anyString(), any(Duration.class));
    }

    @Test
    void redisFailureFallsBackToDatabaseWithoutWritingCache() {
        when(redisTemplate.hasKey(RedisKeys.nullActivityKey(1L)))
                .thenThrow(new RuntimeException("redis down"));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.stockKey(1L))).thenReturn("4");
        when(activityMapper.selectById(1L)).thenReturn(publishedActivity());
        when(couponMapper.selectOne(any())).thenReturn(coupon());

        ActivityVO result = activityService.getActivityDetail(1L);

        assertEquals("数据库活动", result.getTitle());
        assertEquals(4, result.getAvailableStock());
        verify(valueOperations, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void evictionDeletesDetailAndNullCacheKeys() {
        activityService.evictActivityCache(1L);

        verify(redisTemplate).delete(List.of(
                RedisKeys.activityKey(1L),
                RedisKeys.nullActivityKey(1L)));
    }

    @Test
    void invalidActivityIdIsRejected() {
        BizException exception = assertThrows(BizException.class,
                () -> activityService.getActivityDetail(0L));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
        verifyNoInteractions(activityMapper, couponMapper, redisTemplate);
    }

    private Activity publishedActivity() {
        Activity activity = new Activity();
        activity.setId(1L);
        activity.setTitle("数据库活动");
        activity.setDescription("desc");
        activity.setStatus(ActivityStatus.PUBLISHED.getCode());
        activity.setStartTime(LocalDateTime.of(2026, 12, 25, 10, 0));
        activity.setEndTime(LocalDateTime.of(2026, 12, 25, 12, 0));
        return activity;
    }

    private SeckillCoupon coupon() {
        SeckillCoupon coupon = new SeckillCoupon();
        coupon.setId(5L);
        coupon.setActivityId(1L);
        coupon.setName("测试券");
        coupon.setFaceValue(new BigDecimal("20.00"));
        coupon.setPrice(new BigDecimal("0.01"));
        coupon.setTotalStock(100);
        coupon.setAvailableStock(10);
        return coupon;
    }
}
