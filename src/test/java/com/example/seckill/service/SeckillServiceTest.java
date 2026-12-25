package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.mq.OrderMessage;
import com.example.seckill.mq.OrderMessageProducer;
import com.example.seckill.util.RedisKeys;
import com.example.seckill.vo.ActivityVO;
import com.example.seckill.vo.SeckillResultVO;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillServiceTest {

    private static final Long ACTIVITY_ID = 1L;
    private static final Long USER_ID = 2L;
    private static final Long COUPON_ID = 5L;
    private static final String ORDER_NO = "S2026122323010100000001";

    @Mock
    private ActivityService activityService;
    @Mock
    private SeckillRateLimiter seckillRateLimiter;
    @Mock
    private RedisLuaScripts redisLuaScripts;
    @Mock
    private OrderNoGenerator orderNoGenerator;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private OrderMessageProducer orderMessageProducer;

    private SeckillService seckillService;

    @BeforeEach
    void setUp() {
        seckillService = new SeckillService(activityService, seckillRateLimiter, redisLuaScripts,
                orderNoGenerator, redisTemplate, orderMessageProducer);
    }

    @Test
    void successReservesStockAndPublishesOrderMessage() {
        stubAllowedUser();
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(publishedActivity());
        when(orderNoGenerator.nextOrderNo()).thenReturn(ORDER_NO);
        when(redisLuaScripts.executeSeckill(eq(ACTIVITY_ID), eq(USER_ID), eq(ORDER_NO), anyLong()))
                .thenReturn(0L);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(orderMessageProducer.send(any(OrderMessage.class))).thenReturn(true);

        SeckillService.SeckillOutcome outcome = seckillService.seckill(ACTIVITY_ID, USER_ID);

        SeckillResultVO data = outcome.data();
        assertEquals(ORDER_NO, data.getOrderNo());
        assertEquals("QUEUED", data.getStatus());
        assertTrue(outcome.message().contains("成功"));
        verify(valueOperations).set(eq(RedisKeys.queuedOrderKey(ORDER_NO)), eq("2"),
                eq(Duration.ofHours(24)));

        ArgumentCaptor<OrderMessage> captor = ArgumentCaptor.forClass(OrderMessage.class);
        verify(orderMessageProducer).send(captor.capture());
        OrderMessage message = captor.getValue();
        assertEquals(ORDER_NO, message.getOrderNo());
        assertEquals(USER_ID, message.getUserId());
        assertEquals(ACTIVITY_ID, message.getActivityId());
        assertEquals(COUPON_ID, message.getCouponId());
        assertEquals(new BigDecimal("0.01"), message.getAmount());
        assertNotNull(message.getCreateTime());
        verify(redisLuaScripts).executeSeckill(eq(ACTIVITY_ID), eq(USER_ID), eq(ORDER_NO), anyLong());
    }

    @Test
    void duplicateRequestReturnsExistingOrderNoWithoutRepublishing() {
        stubAllowedUser();
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(publishedActivity());
        when(orderNoGenerator.nextOrderNo()).thenReturn("S-NEW");
        when(redisLuaScripts.executeSeckill(eq(ACTIVITY_ID), eq(USER_ID), eq("S-NEW"), anyLong()))
                .thenReturn(2L);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(RedisKeys.orderKey(ACTIVITY_ID, USER_ID))).thenReturn("S-OLD");

        SeckillService.SeckillOutcome outcome = seckillService.seckill(ACTIVITY_ID, USER_ID);

        assertEquals("S-OLD", outcome.data().getOrderNo());
        assertEquals("QUEUED", outcome.data().getStatus());
        verify(orderMessageProducer, never()).send(any(OrderMessage.class));
        verify(orderMessageProducer, never()).send(any());
    }

    @Test
    void rateLimitRejectsBeforeActivityLookup() {
        when(seckillRateLimiter.tryAcquire(USER_ID)).thenReturn(false);

        BizException exception = assertThrows(BizException.class,
                () -> seckillService.seckill(ACTIVITY_ID, USER_ID));

        assertEquals(ErrorCode.TOO_MANY_REQUESTS, exception.getErrorCode());
        verifyNoInteractions(activityService);
        verifyNoInteractions(redisLuaScripts);
        verifyNoInteractions(orderNoGenerator);
    }

    @Test
    void activityNotStartedIsRejected() {
        stubAllowedUser();
        ActivityVO activity = publishedActivity();
        activity.setStartTime(LocalDateTime.now().plusMinutes(5));
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(activity);

        BizException exception = assertThrows(BizException.class,
                () -> seckillService.seckill(ACTIVITY_ID, USER_ID));

        assertEquals(ErrorCode.ACTIVITY_NOT_STARTED, exception.getErrorCode());
        verifyNoInteractions(redisLuaScripts);
        verifyNoInteractions(orderNoGenerator);
        verifyNoInteractions(orderMessageProducer);
    }

    @Test
    void activityEndedIsRejected() {
        stubAllowedUser();
        ActivityVO activity = publishedActivity();
        activity.setStartTime(LocalDateTime.now().minusHours(2));
        activity.setEndTime(LocalDateTime.now().minusMinutes(1));
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(activity);

        BizException exception = assertThrows(BizException.class,
                () -> seckillService.seckill(ACTIVITY_ID, USER_ID));

        assertEquals(ErrorCode.ACTIVITY_ENDED, exception.getErrorCode());
        verifyNoInteractions(redisLuaScripts);
    }

    @Test
    void activityEndingBetweenCheckAndLuaTriggersCompensation() {
        stubAllowedUser();
        ActivityVO activity = publishedActivity();
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(activity);
        when(orderNoGenerator.nextOrderNo()).thenReturn(ORDER_NO);
        when(redisLuaScripts.executeSeckill(eq(ACTIVITY_ID), eq(USER_ID), eq(ORDER_NO), anyLong()))
                .thenAnswer(invocation -> {
                    activity.setEndTime(LocalDateTime.now().minusSeconds(1));
                    return 0L;
                });
        when(redisLuaScripts.executeRollback(ACTIVITY_ID, USER_ID, ORDER_NO)).thenReturn(1L);

        BizException exception = assertThrows(BizException.class,
                () -> seckillService.seckill(ACTIVITY_ID, USER_ID));

        assertEquals(ErrorCode.ACTIVITY_ENDED, exception.getErrorCode());
        verify(redisLuaScripts).executeRollback(ACTIVITY_ID, USER_ID, ORDER_NO);
        verify(redisTemplate).delete(RedisKeys.queuedOrderKey(ORDER_NO));
        verify(orderMessageProducer, never()).send(any(OrderMessage.class));
    }

    @Test
    void soldOutLuaResultIsRejected() {
        stubAllowedUser();
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(publishedActivity());
        when(orderNoGenerator.nextOrderNo()).thenReturn(ORDER_NO);
        when(redisLuaScripts.executeSeckill(eq(ACTIVITY_ID), eq(USER_ID), eq(ORDER_NO), anyLong()))
                .thenReturn(1L);

        BizException exception = assertThrows(BizException.class,
                () -> seckillService.seckill(ACTIVITY_ID, USER_ID));

        assertEquals(ErrorCode.STOCK_EMPTY, exception.getErrorCode());
        verifyNoInteractions(orderMessageProducer);
    }

    @Test
    void unPreheatedStockIsRejected() {
        stubAllowedUser();
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(publishedActivity());
        when(orderNoGenerator.nextOrderNo()).thenReturn(ORDER_NO);
        when(redisLuaScripts.executeSeckill(eq(ACTIVITY_ID), eq(USER_ID), eq(ORDER_NO), anyLong()))
                .thenReturn(3L);

        BizException exception = assertThrows(BizException.class,
                () -> seckillService.seckill(ACTIVITY_ID, USER_ID));

        assertEquals(ErrorCode.SYSTEM_ERROR, exception.getErrorCode());
        assertTrue(exception.getMessage().contains("未预热"));
        verifyNoInteractions(orderMessageProducer);
    }

    @Test
    void publishFailureCompensatesRedisAndReturnsSystemError() {
        stubAllowedUser();
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(publishedActivity());
        when(orderNoGenerator.nextOrderNo()).thenReturn(ORDER_NO);
        when(redisLuaScripts.executeSeckill(eq(ACTIVITY_ID), eq(USER_ID), eq(ORDER_NO), anyLong()))
                .thenReturn(0L);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(orderMessageProducer.send(any(OrderMessage.class))).thenReturn(false);
        when(redisLuaScripts.executeRollback(ACTIVITY_ID, USER_ID, ORDER_NO)).thenReturn(1L);

        BizException exception = assertThrows(BizException.class,
                () -> seckillService.seckill(ACTIVITY_ID, USER_ID));

        assertEquals(ErrorCode.SYSTEM_ERROR, exception.getErrorCode());
        verify(redisLuaScripts).executeRollback(ACTIVITY_ID, USER_ID, ORDER_NO);
        verify(redisTemplate).delete(RedisKeys.queuedOrderKey(ORDER_NO));
    }

    @Test
    void queuedSnapshotWriteFailureDoesNotBlockPublishing() {
        stubAllowedUser();
        when(activityService.getActivityDetail(ACTIVITY_ID)).thenReturn(publishedActivity());
        when(orderNoGenerator.nextOrderNo()).thenReturn(ORDER_NO);
        when(redisLuaScripts.executeSeckill(eq(ACTIVITY_ID), eq(USER_ID), eq(ORDER_NO), anyLong()))
                .thenReturn(0L);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        doThrow(new RuntimeException("redis write failed"))
                .when(valueOperations).set(anyString(), anyString(), any(Duration.class));
        when(orderMessageProducer.send(any(OrderMessage.class))).thenReturn(true);

        SeckillService.SeckillOutcome outcome = seckillService.seckill(ACTIVITY_ID, USER_ID);

        assertEquals(ORDER_NO, outcome.data().getOrderNo());
        verify(orderMessageProducer).send(any(OrderMessage.class));
        verify(redisLuaScripts, never()).executeRollback(anyLong(), anyLong(), anyString());
    }

    private void stubAllowedUser() {
        when(seckillRateLimiter.tryAcquire(USER_ID)).thenReturn(true);
    }

    private ActivityVO publishedActivity() {
        LocalDateTime now = LocalDateTime.now();
        return ActivityVO.builder()
                .id(ACTIVITY_ID)
                .status(1)
                .startTime(now.minusMinutes(5))
                .endTime(now.plusMinutes(10))
                .couponId(COUPON_ID)
                .price(new BigDecimal("0.01"))
                .build();
    }
}
