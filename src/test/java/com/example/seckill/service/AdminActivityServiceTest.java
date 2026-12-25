package com.example.seckill.service;

import com.example.seckill.common.ActivityStatus;
import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.dto.UpdateActivityRequest;
import com.example.seckill.entity.Activity;
import com.example.seckill.entity.SeckillCoupon;
import com.example.seckill.mapper.ActivityMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.vo.ActivityVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminActivityServiceTest {

    @Mock
    private ActivityMapper activityMapper;
    @Mock
    private SeckillCouponMapper couponMapper;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ActivityService activityService;
    @Mock
    private PlatformTransactionManager transactionManager;

    private AdminActivityService adminActivityService;

    @BeforeEach
    void setUp() {
        lenient().when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());
        adminActivityService = new AdminActivityService(activityMapper, couponMapper, redisTemplate,
                new ActivityAssembler(), activityService, transactionManager);
    }

    @Test
    void updateDraftActivityUpdatesBothTablesAndEvictsCache() {
        Activity activity = draftActivity();
        SeckillCoupon coupon = coupon();
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(couponMapper.selectOne(any())).thenReturn(coupon);
        when(activityMapper.updateEditableFields(any(Activity.class))).thenReturn(1);
        when(couponMapper.updateEditableFields(any(SeckillCoupon.class))).thenReturn(1);
        UpdateActivityRequest request = updateRequest(LocalDateTime.now().plusHours(1),
                LocalDateTime.now().plusHours(2));
        request.setTitle("  新标题  ");
        request.setDescription(" 新描述 ");
        request.setCouponName(" 新券 ");

        ActivityVO result = adminActivityService.updateActivity(1L, request);

        assertEquals("新标题", activity.getTitle());
        assertEquals("新描述", activity.getDescription());
        assertEquals("新券", coupon.getName());
        assertEquals("新标题", result.getTitle());
        assertEquals("新券", result.getCouponName());
        verify(activityMapper).updateEditableFields(activity);
        verify(couponMapper).updateEditableFields(coupon);
        verify(transactionManager).commit(any(TransactionStatus.class));
        verify(activityService).evictActivityCache(1L);
    }

    @Test
    void publishedActivityCannotChangeTimes() {
        Activity activity = publishedActivity();
        SeckillCoupon coupon = coupon();
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(couponMapper.selectOne(any())).thenReturn(coupon);
        UpdateActivityRequest request = updateRequest(LocalDateTime.now().plusHours(2),
                LocalDateTime.now().plusHours(3));

        BizException exception = assertThrows(BizException.class,
                () -> adminActivityService.updateActivity(1L, request));

        assertEquals(ErrorCode.CONFLICT, exception.getErrorCode());
        assertEquals("已发布活动不能修改开始或结束时间", exception.getMessage());
        verify(activityMapper, never()).updateEditableFields(any(Activity.class));
        verify(activityService, never()).evictActivityCache(any());
        verifyNoInteractions(transactionManager);
    }

    @Test
    void endedActivityCannotBeUpdated() {
        Activity activity = publishedActivity();
        activity.setEndTime(LocalDateTime.now().minusMinutes(1));
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(couponMapper.selectOne(any())).thenReturn(coupon());
        UpdateActivityRequest request = updateRequest(LocalDateTime.now().plusHours(1),
                LocalDateTime.now().plusHours(2));

        BizException exception = assertThrows(BizException.class,
                () -> adminActivityService.updateActivity(1L, request));

        assertEquals(ErrorCode.ACTIVITY_ENDED, exception.getErrorCode());
        verify(activityMapper, never()).updateEditableFields(any(Activity.class));
        verify(activityService, never()).evictActivityCache(any());
    }

    @Test
    void draftUpdateWithPastEndTimeIsRejected() {
        Activity activity = draftActivity();
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(couponMapper.selectOne(any())).thenReturn(coupon());
        UpdateActivityRequest request = updateRequest(LocalDateTime.now().minusHours(2),
                LocalDateTime.now().minusSeconds(1));

        BizException exception = assertThrows(BizException.class,
                () -> adminActivityService.updateActivity(1L, request));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getErrorCode());
        verify(activityMapper, never()).updateEditableFields(any(Activity.class));
        verifyNoInteractions(activityService);
    }

    @Test
    void missingActivityIsNotFound() {
        when(activityMapper.selectById(1L)).thenReturn(null);

        BizException exception = assertThrows(BizException.class,
                () -> adminActivityService.updateActivity(1L,
                        updateRequest(LocalDateTime.now().plusHours(1), LocalDateTime.now().plusHours(2))));

        assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode());
        verifyNoInteractions(couponMapper, activityService);
    }

    @Test
    void cacheEvictionFailureReturnsSystemErrorAfterDatabaseCommit() {
        Activity activity = draftActivity();
        SeckillCoupon coupon = coupon();
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(couponMapper.selectOne(any())).thenReturn(coupon);
        when(activityMapper.updateEditableFields(any(Activity.class))).thenReturn(1);
        when(couponMapper.updateEditableFields(any(SeckillCoupon.class))).thenReturn(1);
        doThrow(new RuntimeException("redis down")).when(activityService).evictActivityCache(1L);

        BizException exception = assertThrows(BizException.class,
                () -> adminActivityService.updateActivity(1L,
                        updateRequest(LocalDateTime.now().plusHours(1), LocalDateTime.now().plusHours(2))));

        assertEquals(ErrorCode.SYSTEM_ERROR, exception.getErrorCode());
        assertEquals("活动已更新，但缓存清理失败，请稍后重试", exception.getMessage());
        verify(activityMapper).updateEditableFields(activity);
        verify(couponMapper).updateEditableFields(coupon);
        verify(transactionManager).commit(any(TransactionStatus.class));
    }

    private Activity draftActivity() {
        Activity activity = new Activity();
        activity.setId(1L);
        activity.setTitle("旧标题");
        activity.setStatus(ActivityStatus.DRAFT.getCode());
        activity.setStartTime(LocalDateTime.now().plusHours(1));
        activity.setEndTime(LocalDateTime.now().plusHours(2));
        return activity;
    }

    private Activity publishedActivity() {
        Activity activity = draftActivity();
        activity.setStatus(ActivityStatus.PUBLISHED.getCode());
        return activity;
    }

    private SeckillCoupon coupon() {
        SeckillCoupon coupon = new SeckillCoupon();
        coupon.setId(5L);
        coupon.setActivityId(1L);
        coupon.setName("旧券");
        coupon.setFaceValue(new BigDecimal("20.00"));
        coupon.setPrice(new BigDecimal("0.01"));
        coupon.setTotalStock(100);
        coupon.setAvailableStock(100);
        return coupon;
    }

    private UpdateActivityRequest updateRequest(LocalDateTime start, LocalDateTime end) {
        UpdateActivityRequest request = new UpdateActivityRequest();
        request.setTitle("新标题");
        request.setDescription("新描述");
        request.setStartTime(start);
        request.setEndTime(end);
        request.setCouponName("新券");
        request.setFaceValue(new BigDecimal("20.00"));
        request.setPrice(new BigDecimal("0.01"));
        return request;
    }
}
