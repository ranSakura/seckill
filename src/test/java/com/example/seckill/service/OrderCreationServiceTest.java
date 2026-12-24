package com.example.seckill.service;

import com.example.seckill.common.BizException;
import com.example.seckill.common.ErrorCode;
import com.example.seckill.config.OrderProperties;
import com.example.seckill.entity.Order;
import com.example.seckill.mapper.OrderMapper;
import com.example.seckill.mapper.SeckillCouponMapper;
import com.example.seckill.mq.OrderCreatedEvent;
import com.example.seckill.mq.OrderMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderCreationServiceTest {

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private SeckillCouponMapper seckillCouponMapper;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private OrderCreationService orderCreationService;

    @BeforeEach
    void setUp() {
        OrderProperties properties = new OrderProperties();
        properties.setPayTimeout(Duration.ofMinutes(30));
        orderCreationService = new OrderCreationService(orderMapper, seckillCouponMapper, properties, eventPublisher);
    }

    @Test
    void createsOrderAfterCasStockDecrease() {
        when(orderMapper.selectByOrderNo("S1")).thenReturn(null);
        when(seckillCouponMapper.decreaseStock(5L, 1L)).thenReturn(1);
        when(orderMapper.insert(any(Order.class))).thenReturn(1);

        LocalDateTime before = LocalDateTime.now().plusMinutes(29);
        orderCreationService.createOrder(message());

        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orderMapper).insert(captor.capture());
        Order saved = captor.getValue();
        assertEquals("S1", saved.getOrderNo());
        assertEquals(2L, saved.getUserId());
        assertEquals(1L, saved.getActivityId());
        assertEquals(5L, saved.getCouponId());
        assertEquals(new BigDecimal("0.01"), saved.getAmount());
        assertEquals(0, saved.getStatus());
        assertTrue(saved.getExpireAt().isAfter(before));
        assertTrue(saved.getExpireAt().isBefore(LocalDateTime.now().plusMinutes(31)));

        ArgumentCaptor<OrderCreatedEvent> eventCaptor = ArgumentCaptor.forClass(OrderCreatedEvent.class);
        verify(eventPublisher).publishEvent(eventCaptor.capture());
        assertEquals("S1", eventCaptor.getValue().orderNo());
        assertEquals(saved.getExpireAt(), eventCaptor.getValue().expireAt());
    }

    @Test
    void existingOrderNoIsIdempotentAndSkipsStockChange() {
        when(orderMapper.selectByOrderNo("S1")).thenReturn(new Order());

        orderCreationService.createOrder(message());

        verify(seckillCouponMapper, never()).decreaseStock(anyLong(), anyLong());
        verify(orderMapper, never()).insert(any(Order.class));
        verify(eventPublisher, never()).publishEvent(any(Object.class));
    }

    @Test
    void databaseStockExhaustedThrowsBizException() {
        when(orderMapper.selectByOrderNo("S1")).thenReturn(null);
        when(seckillCouponMapper.decreaseStock(5L, 1L)).thenReturn(0);

        BizException exception = assertThrows(BizException.class,
                () -> orderCreationService.createOrder(message()));

        assertEquals(ErrorCode.STOCK_EMPTY, exception.getErrorCode());
        verify(orderMapper, never()).insert(any(Order.class));
        verify(eventPublisher, never()).publishEvent(any(Object.class));
    }

    private OrderMessage message() {
        return OrderMessage.builder()
                .orderNo("S1")
                .userId(2L)
                .activityId(1L)
                .couponId(5L)
                .amount(new BigDecimal("0.01"))
                .createTime(LocalDateTime.now())
                .build();
    }
}
