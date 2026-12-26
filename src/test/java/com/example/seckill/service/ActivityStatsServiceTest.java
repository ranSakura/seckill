package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.entity.Activity;
import com.example.seckill.entity.SeckillCoupon;
import com.example.seckill.mapper.ActivityMapper;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.ActivityStatsVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ActivityStatsServiceTest {

    @Mock
    private ActivityMapper activityMapper;
    @Mock
    private SeckillCouponMapper seckillCouponMapper;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private SetOperations<String, String> setOperations;

    private ActivityStatsService activityStatsService;

    @BeforeEach
    void setUp() {
        activityStatsService = new ActivityStatsService(activityMapper, seckillCouponMapper,
                orderMapper, redisTemplate);
    }

    @Test
    void returnsRedisAndDatabaseReconciliationData() {
        when(activityMapper.selectById(1L)).thenReturn(new Activity());
        SeckillCoupon coupon = new SeckillCoupon();
        coupon.setTotalStock(100);
        coupon.setAvailableStock(0);
        when(seckillCouponMapper.selectOne(any())).thenReturn(coupon);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.stockKey(1L))).thenReturn("0");
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.size(RedisKeys.usersKey(1L))).thenReturn(100L);
        when(orderMapper.selectCount(any())).thenReturn(100L, 100L, 0L, 0L);

        ActivityStatsVO stats = activityStatsService.getStats(1L);

        assertEquals(100, stats.getTotalStock());
        assertEquals(0, stats.getDbStock());
        assertEquals(0L, stats.getRedisStock());
        assertEquals(100L, stats.getRedisUsers());
        assertEquals(100L, stats.getOrderCount());
        assertEquals(100L, stats.getPendingCount());
        assertEquals(0L, stats.getPaidCount());
        assertEquals(0L, stats.getClosedCount());
        assertTrue(stats.getDbStockConsistent());
        assertTrue(stats.getRedisStockConsistent());
    }

    @Test
    void redisFailureDegradesOnlyRedisFields() {
        when(activityMapper.selectById(1L)).thenReturn(new Activity());
        SeckillCoupon coupon = new SeckillCoupon();
        coupon.setTotalStock(100);
        coupon.setAvailableStock(99);
        when(seckillCouponMapper.selectOne(any())).thenReturn(coupon);
        when(redisTemplate.opsForValue()).thenThrow(new RuntimeException("redis down"));
        when(orderMapper.selectCount(any())).thenReturn(1L, 1L, 0L, 0L);

        ActivityStatsVO stats = activityStatsService.getStats(1L);

        assertEquals(100, stats.getTotalStock());
        assertEquals(99, stats.getDbStock());
        assertNull(stats.getRedisStock());
        assertNull(stats.getRedisUsers());
        assertEquals(1L, stats.getOrderCount());
        assertTrue(stats.getDbStockConsistent());
        assertNull(stats.getRedisStockConsistent());
        verify(redisTemplate, never()).opsForSet();
    }

    @Test
    void inconsistentStockIsReported() {
        when(activityMapper.selectById(1L)).thenReturn(new Activity());
        SeckillCoupon coupon = new SeckillCoupon();
        coupon.setTotalStock(100);
        coupon.setAvailableStock(0);
        when(seckillCouponMapper.selectOne(any())).thenReturn(coupon);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.stockKey(1L))).thenReturn("5");
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.size(RedisKeys.usersKey(1L))).thenReturn(90L);
        when(orderMapper.selectCount(any())).thenReturn(100L, 90L, 0L, 10L);

        ActivityStatsVO stats = activityStatsService.getStats(1L);

        assertEquals(100, stats.getTotalStock());
        assertEquals(0, stats.getDbStock());
        assertEquals(5L, stats.getRedisStock());
        assertEquals(90L, stats.getRedisUsers());
        assertFalse(stats.getDbStockConsistent());
        assertFalse(stats.getRedisStockConsistent());
    }

    @Test
    void partialRedisFailureClearsAllRedisFields() {
        when(activityMapper.selectById(1L)).thenReturn(new Activity());
        SeckillCoupon coupon = new SeckillCoupon();
        coupon.setTotalStock(100);
        coupon.setAvailableStock(50);
        when(seckillCouponMapper.selectOne(any())).thenReturn(coupon);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.stockKey(1L))).thenReturn("50");
        when(redisTemplate.opsForSet()).thenThrow(new RuntimeException("redis set failed"));
        when(orderMapper.selectCount(any())).thenReturn(50L, 50L, 0L, 0L);

        ActivityStatsVO stats = activityStatsService.getStats(1L);

        assertNull(stats.getRedisStock());
        assertNull(stats.getRedisUsers());
        assertTrue(stats.getDbStockConsistent());
        assertNull(stats.getRedisStockConsistent());
    }

    @Test
    void missingActivityIsNotFound() {
        when(activityMapper.selectById(1L)).thenReturn(null);

        BizException exception = assertThrows(BizException.class,
                () -> activityStatsService.getStats(1L));

        assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode());
    }

    @Test
    void getStatsUsesRepeatableReadSnapshot() throws NoSuchMethodException {
        Transactional transaction = ActivityStatsService.class
                .getMethod("getStats", Long.class)
                .getAnnotation(Transactional.class);

        assertNotNull(transaction);
        assertTrue(transaction.readOnly());
        assertEquals(Isolation.REPEATABLE_READ, transaction.isolation());
    }

    @Test
    void invalidActivityIdIsRejected() {
        BizException exception = assertThrows(BizException.class,
                () -> activityStatsService.getStats(0L));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
    }
}
