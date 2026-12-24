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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderPaymentServiceTest {

    private static final Long USER_ID = 2L;
    private static final String ORDER_NO = "S1";

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private SeckillCouponMapper seckillCouponMapper;
    @Mock
    private UserCouponMapper userCouponMapper;

    private OrderPaymentService orderPaymentService;

    @BeforeEach
    void setUp() {
        orderPaymentService = new OrderPaymentService(orderMapper, seckillCouponMapper, userCouponMapper);
    }

    @Test
    void pendingOrderPaymentUpdatesStatusAndIssuesCoupon() {
        Order order = order();
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(order);
        when(orderMapper.payIfPending(anyString(), anyLong(), any(LocalDateTime.class))).thenReturn(1);
        when(seckillCouponMapper.selectById(5L)).thenReturn(coupon());
        when(userCouponMapper.insert(any(UserCoupon.class))).thenReturn(1);

        OrderPaymentService.PaymentResult result = orderPaymentService.payOrder(ORDER_NO, USER_ID);

        assertFalse(result.alreadyPaid());
        assertSame(order, result.order());
        assertEquals(OrderStatus.PAID.getCode(), result.order().getStatus());
        assertNotNull(result.order().getPaidAt());

        verify(orderMapper).payIfPending(anyString(), anyLong(), any(LocalDateTime.class));
        ArgumentCaptor<UserCoupon> captor = ArgumentCaptor.forClass(UserCoupon.class);
        verify(userCouponMapper).insert(captor.capture());
        UserCoupon issued = captor.getValue();
        assertEquals(USER_ID, issued.getUserId());
        assertEquals(5L, issued.getCouponId());
        assertEquals(ORDER_NO, issued.getOrderNo());
        assertEquals(new BigDecimal("10.00"), issued.getFaceValue());
        assertEquals(UserCouponStatus.UNUSED.getCode(), issued.getStatus());
        assertNotNull(issued.getReceivedAt());
    }

    @Test
    void alreadyPaidOrderIsIdempotentAndDoesNotIssueCouponAgain() {
        Order paid = order();
        paid.setStatus(OrderStatus.PAID.getCode());
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(paid);

        OrderPaymentService.PaymentResult result = orderPaymentService.payOrder(ORDER_NO, USER_ID);

        assertTrue(result.alreadyPaid());
        assertSame(paid, result.order());
        verify(orderMapper, never()).payIfPending(anyString(), anyLong(), any(LocalDateTime.class));
        verifyNoInteractions(seckillCouponMapper, userCouponMapper);
    }

    @Test
    void closedOrderIsRejected() {
        Order closed = order();
        closed.setStatus(OrderStatus.CLOSED.getCode());
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(closed);

        BizException exception = assertThrows(BizException.class,
                () -> orderPaymentService.payOrder(ORDER_NO, USER_ID));

        assertEquals(ErrorCode.ORDER_STATUS_INVALID, exception.getErrorCode());
        verify(orderMapper, never()).payIfPending(anyString(), anyLong(), any(LocalDateTime.class));
        verifyNoInteractions(seckillCouponMapper, userCouponMapper);
    }

    @Test
    void expiredPendingOrderIsRejected() {
        Order expired = order();
        expired.setExpireAt(LocalDateTime.now().minusMinutes(1));
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(expired);

        BizException exception = assertThrows(BizException.class,
                () -> orderPaymentService.payOrder(ORDER_NO, USER_ID));

        assertEquals(ErrorCode.ORDER_STATUS_INVALID, exception.getErrorCode());
        verify(orderMapper, never()).payIfPending(anyString(), anyLong(), any(LocalDateTime.class));
    }

    @Test
    void otherUsersOrderIsHiddenAsNotFound() {
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(order());

        BizException exception = assertThrows(BizException.class,
                () -> orderPaymentService.payOrder(ORDER_NO, 999L));

        assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode());
        verifyNoInteractions(seckillCouponMapper, userCouponMapper);
    }

    @Test
    void missingOrderIsNotFound() {
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(null);

        BizException exception = assertThrows(BizException.class,
                () -> orderPaymentService.payOrder(ORDER_NO, USER_ID));

        assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode());
        verifyNoInteractions(seckillCouponMapper, userCouponMapper);
    }

    @Test
    void casUpdateZeroRowsThrowsStatusInvalid() {
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(order());
        when(orderMapper.payIfPending(anyString(), anyLong(), any(LocalDateTime.class))).thenReturn(0);

        BizException exception = assertThrows(BizException.class,
                () -> orderPaymentService.payOrder(ORDER_NO, USER_ID));

        assertEquals(ErrorCode.ORDER_STATUS_INVALID, exception.getErrorCode());
        verifyNoInteractions(seckillCouponMapper, userCouponMapper);
    }

    @Test
    void missingCouponThrowsBeforeIssuingUserCoupon() {
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(order());
        when(orderMapper.payIfPending(anyString(), anyLong(), any(LocalDateTime.class))).thenReturn(1);
        when(seckillCouponMapper.selectById(5L)).thenReturn(null);

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> orderPaymentService.payOrder(ORDER_NO, USER_ID));

        assertTrue(exception.getMessage().contains("优惠券不存在"));
        verify(userCouponMapper, never()).insert(any(UserCoupon.class));
    }

    @Test
    void userCouponInsertFailureThrows() {
        when(orderMapper.selectByOrderNoForUpdate(ORDER_NO)).thenReturn(order());
        when(orderMapper.payIfPending(anyString(), anyLong(), any(LocalDateTime.class))).thenReturn(1);
        when(seckillCouponMapper.selectById(5L)).thenReturn(coupon());
        when(userCouponMapper.insert(any(UserCoupon.class))).thenReturn(0);

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> orderPaymentService.payOrder(ORDER_NO, USER_ID));

        assertTrue(exception.getMessage().contains("用户券插入失败"));
    }

    private Order order() {
        Order order = new Order();
        order.setId(10L);
        order.setOrderNo(ORDER_NO);
        order.setUserId(USER_ID);
        order.setActivityId(1L);
        order.setCouponId(5L);
        order.setAmount(new BigDecimal("0.01"));
        order.setStatus(OrderStatus.PENDING.getCode());
        order.setExpireAt(LocalDateTime.now().plusMinutes(10));
        return order;
    }

    private SeckillCoupon coupon() {
        SeckillCoupon coupon = new SeckillCoupon();
        coupon.setId(5L);
        coupon.setActivityId(1L);
        coupon.setFaceValue(new BigDecimal("10.00"));
        return coupon;
    }
}
